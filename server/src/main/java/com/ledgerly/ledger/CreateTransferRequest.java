package com.ledgerly.ledger;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Request payload for {@code POST /api/transfers}.
 */
public record CreateTransferRequest(
    @NotNull(message = "sourceAccountId is required")
    Long sourceAccountId,

    @NotNull(message = "destinationAccountId is required")
    Long destinationAccountId,

    @NotNull(message = "amountMinor is required")
    @Positive(message = "amountMinor must be positive")
    Long amountMinor,

    @Size(max = 500, message = "memo must be at most 500 characters")
    String memo
) {
}
