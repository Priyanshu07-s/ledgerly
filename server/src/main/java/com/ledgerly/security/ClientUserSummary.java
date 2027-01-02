package com.ledgerly.security;

/**
 * Public client-user projection returned to ADMIN callers; contains no credential or secret fields.
 */
public record ClientUserSummary(
    long id,
    String username,
    String clientId,
    boolean enabled
) {
}
