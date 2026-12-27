package com.ledgerly.support;

import org.springframework.core.env.Environment;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Safety guard ensuring tests only run and clean against a PostgreSQL database whose name ends in _test.
 */
public final class TestDatabaseGuard {

    private TestDatabaseGuard() {
    }

    public static String extractDatabaseName(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException("Refusing to run tests: database URL is blank.");
        }
        if (!jdbcUrl.startsWith("jdbc:postgresql://")) {
            throw new IllegalStateException("Refusing to run tests: expected jdbc:postgresql:// URL, got: " + jdbcUrl);
        }
        String withoutQuery = jdbcUrl.split("\\?", 2)[0];
        int lastSlash = withoutQuery.lastIndexOf('/');
        if (lastSlash < "jdbc:postgresql://".length() || lastSlash == withoutQuery.length() - 1) {
            throw new IllegalStateException("Refusing to run tests: cannot determine database name from URL: " + jdbcUrl);
        }
        return withoutQuery.substring(lastSlash + 1);
    }

    public static void assertTestDatabaseUrl(String jdbcUrl) {
        String dbName = extractDatabaseName(jdbcUrl);
        if (!dbName.endsWith("_test")) {
            throw new IllegalStateException(
                "Refusing to run tests: database name must end with '_test', got '" + dbName + "'"
            );
        }
    }

    public static Connection openOwnerConnection(Environment environment) throws SQLException {
        String url = environment.getRequiredProperty("LEDGERLY_TEST_DB_URL");
        String user = environment.getRequiredProperty("LEDGERLY_TEST_DB_USER");
        String password = environment.getRequiredProperty("LEDGERLY_TEST_DB_PASSWORD");
        assertTestDatabaseUrl(url);
        return DriverManager.getConnection(url, user, password);
    }
}
