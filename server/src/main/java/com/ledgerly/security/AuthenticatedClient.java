package com.ledgerly.security;

import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Authenticated caller identity extracted strictly from the verified JWT claims.
 */
public record AuthenticatedClient(
    String username,
    String clientId,
    UserRole role
) {
    public static AuthenticatedClient from(Jwt jwt) {
        if (jwt == null) {
            throw new InsufficientAuthenticationException("Missing JWT principal");
        }
        String username = jwt.getSubject();
        String clientId = jwt.getClaimAsString("client_id");
        String roleClaim = jwt.getClaimAsString("role");

        if (username == null || username.isBlank()
            || clientId == null || clientId.isBlank()
            || roleClaim == null || roleClaim.isBlank()) {
            throw new InsufficientAuthenticationException("JWT missing required identity claims");
        }
        try {
            return new AuthenticatedClient(username, clientId, UserRole.valueOf(roleClaim));
        } catch (IllegalArgumentException ex) {
            throw new InsufficientAuthenticationException("JWT contains unsupported role");
        }
    }
}
