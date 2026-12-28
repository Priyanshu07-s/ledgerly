package com.ledgerly.security;

import jakarta.validation.constraints.NotBlank;

/**
 * Request payload for {@code POST /api/auth/login}.
 */
public record LoginRequest(
    @NotBlank(message = "username is required")
    String username,

    @NotBlank(message = "password is required")
    String password
) {
}
