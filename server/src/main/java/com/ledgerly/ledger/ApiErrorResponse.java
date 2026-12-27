package com.ledgerly.ledger;

import java.time.Instant;

/**
 * Safe API error payload. Never includes account balances, secrets, or stack traces.
 */
public record ApiErrorResponse(
    String code,
    String message,
    Instant timestamp
) {
    public static ApiErrorResponse of(String code, String message) {
        return new ApiErrorResponse(code, message, Instant.now());
    }
}
