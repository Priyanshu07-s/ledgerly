package com.ledgerly.ledger;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Request payload for {@code POST /api/accounts}.
 */
public record CreateAccountRequest(
    @NotNull(message = "accountType is required")
    AccountType accountType,

    @NotBlank(message = "currency is required")
    @Pattern(regexp = "^[A-Z]{3}$", message = "currency must be a 3-letter uppercase ISO code")
    String currency,

    @Size(max = 128, message = "ownerClientId must be at most 128 characters")
    String ownerClientId
) {
}
