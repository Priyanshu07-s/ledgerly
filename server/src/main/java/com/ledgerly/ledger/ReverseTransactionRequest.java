package com.ledgerly.ledger;

import jakarta.validation.constraints.Size;

/**
 * Optional request payload for {@code POST /api/transactions/{id}/reverse}.
 */
public record ReverseTransactionRequest(
    @Size(max = 500, message = "memo must be at most 500 characters")
    String memo
) {
}
