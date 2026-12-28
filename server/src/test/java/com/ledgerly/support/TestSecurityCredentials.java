package com.ledgerly.support;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Ephemeral per-JVM test credentials and JWT secret generated at runtime so no
 * secrets are hardcoded in repository configuration files.
 */
public final class TestSecurityCredentials {

    private static final SecureRandom RANDOM = new SecureRandom();

    public static final String JWT_SECRET = resolveOrRandom("LEDGERLY_JWT_SECRET", 48);
    public static final String ADMIN_PASSWORD = resolveOrRandom("LEDGERLY_SEED_ADMIN_PASSWORD", 24);
    public static final String ANALYST_PASSWORD = resolveOrRandom("LEDGERLY_SEED_ANALYST_PASSWORD", 24);
    public static final String CLIENT_PASSWORD = resolveOrRandom("LEDGERLY_SEED_CLIENT_PASSWORD", 24);

    private TestSecurityCredentials() {
    }

    private static String resolveOrRandom(String envName, int byteCount) {
        String envValue = System.getenv(envName);
        if (envValue != null && !envValue.isBlank()) {
            return envValue;
        }
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
