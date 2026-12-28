package com.ledgerly.security;

/**
 * Token response returned by {@code POST /api/auth/login}.
 */
public record LoginResponse(
    String accessToken,
    String tokenType,
    long expiresInSeconds,
    String username,
    String clientId,
    UserRole role
) {
}
