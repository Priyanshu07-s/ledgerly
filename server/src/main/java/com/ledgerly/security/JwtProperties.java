package com.ledgerly.security;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.charset.StandardCharsets;

/**
 * JWT configuration bound from environment variables.
 */
@ConfigurationProperties(prefix = "ledgerly.security.jwt")
public class JwtProperties {

    private static final int MIN_HS256_KEY_BYTES = 32;

    private String secret;
    private long expirationSeconds = 3600L;

    @PostConstruct
    void validate() {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("LEDGERLY_JWT_SECRET must be set and non-blank");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_HS256_KEY_BYTES) {
            throw new IllegalStateException(
                "LEDGERLY_JWT_SECRET must be at least " + MIN_HS256_KEY_BYTES + " bytes for HS256"
            );
        }
        if (expirationSeconds <= 0) {
            throw new IllegalStateException("JWT expirationSeconds must be positive");
        }
    }

    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    public long getExpirationSeconds() {
        return expirationSeconds;
    }

    public void setExpirationSeconds(long expirationSeconds) {
        this.expirationSeconds = expirationSeconds;
    }
}
