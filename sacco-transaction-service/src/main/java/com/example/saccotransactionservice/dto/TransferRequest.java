package com.example.saccotransactionservice.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.Map;

public record TransferRequest(
        @NotBlank @Size(max = 100) String reference,
        @NotBlank @Size(max = 50)  String fromAccountNumber,
        @NotBlank @Size(max = 50)  String toAccountNumber,
        @NotNull @DecimalMin(value = "0.01") BigDecimal amount,
        @NotBlank @Size(max = 255) String description,
        @Size(max = 64) String initiatedBy,
        Map<String, Object> metadata
) {}