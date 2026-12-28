package com.ledgerly.security;

/**
 * Stored application user authenticated via BCrypt passwords and issued JWTs.
 */
public record UserAccount(
    long id,
    String username,
    String clientId,
    String passwordHash,
    UserRole role,
    boolean enabled
) {
}
