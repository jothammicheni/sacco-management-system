INSERT INTO sacco_transaction_db.ledger_accounts
(source_account_id, account_number, member_id, account_category,
 account_name, current_balance, status)
SELECT
    a.id,
    a.account_number,
    a.member_id,
    CASE a.account_type
        WHEN 'SHARES'          THEN 'EQUITY'
        WHEN 'DEPOSITS'        THEN 'LIABILITY'
        WHEN 'HOLIDAY_SAVINGS' THEN 'LIABILITY'
        END,
    CONCAT('Member ', a.account_type, ' — ', a.account_number),
    a.balance,
    CASE a.status WHEN 'ACTIVE' THEN 'ACTIVE' WHEN 'FROZEN' THEN 'FROZEN' END
FROM sacco_account_db.accounts a
WHERE a.deleted_at IS NULL
  AND NOT EXISTS (
    SELECT 1 FROM sacco_transaction_db.ledger_accounts l
    WHERE l.account_number = a.account_number
);