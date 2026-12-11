package com.example.saccotransactionservice.service;


import com.example.saccotransactionservice.dto.TransferRequest;
import com.example.saccotransactionservice.entity.JournalEntry;
import com.example.saccotransactionservice.entity.LedgerAccount;
import com.example.saccotransactionservice.entity.Transaction;
import com.example.saccotransactionservice.enums.*;
import com.example.saccotransactionservice.kafka.events.TransactionOutboxWriter;
import com.example.saccotransactionservice.repository.LedgerAccountRepository;
import com.example.saccotransactionservice.repository.OutboxEventRepository;
import com.example.saccotransactionservice.repository.TransactionRepository;
import lombok.AllArgsConstructor;
import org.apache.kafka.common.errors.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@AllArgsConstructor
public class LedgerServiceImpl {
    private static final String GL_MPESA_FLOAT = "GL-1001";
    private static final String GL_BANK_MAIN   = "GL-1002";
    private static final String GL_CASH_VAULT  = "GL-1003";
    private static final String GL_FEE_REVENUE = "GL-4001";

    private final LedgerAccountRepository ledgerAccountRepository;
    private final TransactionRepository transactionRepository;
    private TransactionOutboxWriter outboxWriter;

    @Transactional

    public Transaction postDeposit(
            String reference,
            String memberId,
            String memberAccountNumber,
            PaymentChannel channel,
            BigDecimal amount,
            String description,
            String initiatedBy,
            Map<String, Object> metadata

    ){
        //handle indeponcy
      return  transactionRepository.findByTransactionReference(reference)
              .orElseGet(()->executeDeposit(
                      reference, memberId, memberAccountNumber, channel, amount, description, initiatedBy, metadata

              ));

    }

    /// handle member to member transfer
    @Transactional
    public Transaction postTransfer(TransferRequest transferRequest){
        return transactionRepository.findByTransactionReference(transferRequest.reference())
                .orElseGet(()->executeTransfer(transferRequest));
    }

    /// deposit to sacco logic
    private Transaction executeDeposit(
            String reference,
            String memberId,
            String memberAccountNumber,
            PaymentChannel channel,
            BigDecimal amount,
            String description,
            String initiatedBy,
            Map<String, Object> metadata
    ){
        if(amount==null || amount.compareTo(BigDecimal.ZERO)<=0){
            throw  new IllegalArgumentException("The deposit amount cannot be zero or less");
        }

        // now get the vault channel

        String glAccountNumber = resolveGlAccount(channel);
        LedgerAccount glAccount;
        LedgerAccount memberAccount;

        // lock the  active roles
        if(glAccountNumber.compareTo(memberAccountNumber)<0){
            glAccount = lockActiveAccount(glAccountNumber);
            memberAccount = lockActiveAccount(memberAccountNumber);
        }else {
            memberAccount = lockActiveAccount(memberAccountNumber);
            glAccount = lockActiveAccount(glAccountNumber);
        }

        ///compute balances

        BigDecimal newGlAccountBalance= glAccount.getCurrentBalance().add(amount);
        BigDecimal newMemberBalance= memberAccount.getCurrentBalance().add(amount);

        Transaction tx= Transaction.builder()
                .transactionUuid(UUID.randomUUID().toString())
                .transactionReference(reference)
                .memberId(memberId)
                .accountNumber(memberAccountNumber)
                .transactionType(TransactionType.DEPOSIT)
                .paymentChannel(channel)
                .description(description)
                .amount(amount)
                .status(TransactionStatus.COMPLETED)
                .initiatedBy(initiatedBy != null ? initiatedBy : "SYSTEM")
                .metadata(metadata)
                .build();

        JournalEntry  debitEntry= JournalEntry.builder()
                .ledgerAccount(glAccount)
                .entryType(EntryType.DEBIT)
                .amount(amount)
                .balanceAfter(newGlAccountBalance)
                .build();
        JournalEntry creditEntry= JournalEntry.builder()
                .ledgerAccount(memberAccount)
                .entryType(EntryType.CREDIT)
                .amount(amount)
                .balanceAfter(newMemberBalance)
                .build();

        tx.addJournalEntry(debitEntry);
        tx.addJournalEntry(creditEntry);


        //enforce the zero sum math
        assertBalanced(tx.getJournalEntries());

        // porpulate the new balances

        memberAccount.setCurrentBalance(newMemberBalance);
        glAccount.setCurrentBalance(newGlAccountBalance);

        Transaction savedTx =transactionRepository.save(tx);
        outboxWriter.writeTransactionCreated(savedTx);
        return  savedTx;
    }


    /// member to member transfer logic
    private Transaction executeTransfer(TransferRequest req) {

        // 1. Validate amount
        if (req.amount() == null || req.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Transfer amount must be greater than zero");
        }

        // 2. Validate from != to
        if (req.fromAccountNumber().equals(req.toAccountNumber())) {
            throw new IllegalArgumentException("Cannot transfer to the same account");
        }

        // 3. Lock both accounts in deterministic order (avoids deadlock).
        //    The lock IS the read — no separate unlocked read.
        LedgerAccount sender;
        LedgerAccount receiver;
        if (req.fromAccountNumber().compareTo(req.toAccountNumber()) < 0) {
            sender   = lockActiveAccount(req.fromAccountNumber());
            receiver = lockActiveAccount(req.toAccountNumber());
        } else {
            receiver = lockActiveAccount(req.toAccountNumber());
            sender   = lockActiveAccount(req.fromAccountNumber());
        }

        // 4. Fund check on the locked sender
        if (sender.getCurrentBalance().compareTo(req.amount()) < 0) {
            throw new IllegalStateException(
                    "Insufficient funds in account " + sender.getAccountNumber()
                            + ": balance=" + sender.getCurrentBalance()
                            + ", requested=" + req.amount());
        }

        // 5. Compute new balances
        BigDecimal newSenderBalance   = sender.getCurrentBalance().subtract(req.amount());
        BigDecimal newReceiverBalance = receiver.getCurrentBalance().add(req.amount());

        // 6. Build transaction header
        Transaction tx = Transaction.builder()
                .transactionUuid(UUID.randomUUID().toString())
                .transactionReference(req.reference())
                .accountNumber(req.fromAccountNumber())          // sender is the primary account
                .memberId(sender.getMemberId())                  // sender's member, not "TEST"
                .transactionType(TransactionType.TRANSFER)
                .paymentChannel(PaymentChannel.INTERNAL)
                .description(req.description())
                .amount(req.amount())
                .status(TransactionStatus.COMPLETED)
                .initiatedBy(req.initiatedBy() != null ? req.initiatedBy() : "SYSTEM")
                .metadata(req.metadata())
                .build();

        // 7. Double-entry legs: DEBIT sender, CREDIT receiver
        JournalEntry debitEntry = JournalEntry.builder()
                .ledgerAccount(sender)
                .entryType(EntryType.DEBIT)
                .amount(req.amount())
                .balanceAfter(newSenderBalance)
                .build();

        JournalEntry creditEntry = JournalEntry.builder()
                .ledgerAccount(receiver)
                .entryType(EntryType.CREDIT)
                .amount(req.amount())
                .balanceAfter(newReceiverBalance)
                .build();

        tx.addJournalEntry(debitEntry);
        tx.addJournalEntry(creditEntry);

        // 8. Enforce debits == credits
        assertBalanced(tx.getJournalEntries());

        // 9. Apply new balances BEFORE save (dirty-checking flushes at commit)
        sender.setCurrentBalance(newSenderBalance);
        receiver.setCurrentBalance(newReceiverBalance);

        // 10. Persist + outbox (both inside the caller's @Transactional)
        Transaction savedTx = transactionRepository.save(tx);
        outboxWriter.writeTransactionCreated(savedTx);

        // 11. Return the saved entity — not null
        return savedTx;
    }

    private String resolveGlAccount(PaymentChannel channel) {
        return switch (channel) {
            case MPESA    -> GL_MPESA_FLOAT;
            case CASH     -> GL_CASH_VAULT;
            case BANK     -> GL_BANK_MAIN;
            case INTERNAL -> throw new IllegalStateException(
                    "INTERNAL transfers have no GL float — resolveGlAccount must not be called");
        };
    }

    private LedgerAccount lockActiveAccount(String accountNumber){
        LedgerAccount account= ledgerAccountRepository.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(()-> new ResourceNotFoundException("Account Number not found"));
        if(account.getStatus()!= AccountStatus.ACTIVE){
            throw  new IllegalStateException("Account is not active :" + accountNumber);
        }

        return  account;
    }


    private void assertBalanced(List<JournalEntry> entries) {

        if(entries.size()<2){
            throw new IllegalStateException("Double-entry requires at least 2 journal entries");
        }
        BigDecimal debits= entries.stream()
                .filter(e->e.getEntryType()==EntryType.DEBIT)
                .map(JournalEntry::getAmount)
                .reduce(BigDecimal.ZERO , BigDecimal::add);

        BigDecimal credits= entries.stream()
                .filter(e->e.getEntryType()==EntryType.CREDIT)
                .map(JournalEntry:: getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        if(debits.compareTo(credits) !=0){
            throw new IllegalStateException("Unbalanced journal entries! Debits=" + debits + ", Credits=" + credits);
        }
    }




    }
