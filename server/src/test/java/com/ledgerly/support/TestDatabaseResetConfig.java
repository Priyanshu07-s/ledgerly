package com.ledgerly.support;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Resets the _test database via Flyway clean + migrate on test context startup.
 */
@Configuration
@Profile("test")
public class TestDatabaseResetConfig {

    @Bean
    public FlywayMigrationStrategy testFlywayMigrationStrategy(
        @Value("${spring.datasource.url}") String datasourceUrl,
        @Value("${spring.flyway.url}") String flywayUrl
    ) {
        return flyway -> {
            TestDatabaseGuard.assertTestDatabaseUrl(datasourceUrl);
            TestDatabaseGuard.assertTestDatabaseUrl(flywayUrl);
            try (Connection conn = flyway.getConfiguration().getDataSource().getConnection()) {
                TestDatabaseGuard.assertTestDatabaseUrl(conn.getMetaData().getURL());
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to inspect Flyway target database URL", ex);
            }
            flyway.clean();
            flyway.migrate();
        };
    }
}
