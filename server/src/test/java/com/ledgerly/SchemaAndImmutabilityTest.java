package com.ledgerly;

import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.support.TestDatabaseGuard;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class SchemaAndImmutabilityTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Environment environment;

    @Test
    void refusesNonTestDatabaseNames() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertTestDatabaseUrl("jdbc:postgresql://localhost:5432/ledgerly"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("_test");

        assertThatThrownBy(() -> TestDatabaseGuard.assertTestDatabaseUrl("jdbc:postgresql://localhost:5432/ledgerly_prod"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("_test");

        assertThatThrownBy(() -> TestDatabaseGuard.assertTestDatabaseUrl("jdbc:postgresql://localhost:5432/"))
            .isInstanceOf(IllegalStateException.class);

        TestDatabaseGuard.assertTestDatabaseUrl("jdbc:postgresql://localhost:5432/ledgerly_test");
        TestDatabaseGuard.assertTestDatabaseUrl("jdbc:postgresql://localhost:5432/ledgerly_test?sslmode=disable");
    }

    @Test
    void schemaMigratesAndSeedsFundingAccount() {
        String currentUser = jdbcTemplate.queryForObject("SELECT current_user", String.class);
        assertThat(currentUser).isEqualTo("ledgerly_app");

        List<String> tables = jdbcTemplate.queryForList(
            """
            SELECT table_name
              FROM information_schema.tables
             WHERE table_schema = 'public'
               AND table_type = 'BASE TABLE'
             ORDER BY table_name
            """,
            String.class
        );

        assertThat(tables).contains(
            "account_balances",
            "accounts",
            "audit_log",
            "idempotency_records",
            "journal_entries",
            "outbox_events",
            "review_items",
            "risk_assessments",
            "transactions",
            "users"
        );

        Map<String, Object> funding = jdbcTemplate.queryForMap(
            """
            SELECT id, account_type, currency, owner_client_id, status, is_system, allow_negative
              FROM accounts
             WHERE id = ?
            """,
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID
        );

        assertThat(funding.get("id")).isEqualTo(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
        assertThat(funding.get("account_type")).isEqualTo("ASSET");
        assertThat(funding.get("currency")).isEqualTo(LedgerConstants.SYSTEM_FUNDING_CURRENCY);
        assertThat(funding.get("owner_client_id")).isEqualTo(LedgerConstants.SYSTEM_OWNER_CLIENT_ID);
        assertThat(funding.get("status")).isEqualTo("ACTIVE");
        assertThat(funding.get("is_system")).isEqualTo(true);
        assertThat(funding.get("allow_negative")).isEqualTo(true);

        Integer fundingBalanceRows = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM account_balances WHERE account_id = ?",
            Integer.class,
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID
        );
        assertThat(fundingBalanceRows).isZero();
    }

    @Test
    void appRoleCannotUpdateDeleteTruncateOrDisableTriggersOnProtectedTables() throws Exception {
        SeededProtectedRows rows = insertSampleProtectedRows();

        assertAppRoleDenied("UPDATE journal_entries SET amount_minor = 999 WHERE id = " + rows.journalEntryId());
        assertAppRoleDenied("DELETE FROM journal_entries WHERE id = " + rows.journalEntryId());
        assertAppRoleDenied("TRUNCATE TABLE journal_entries");
        assertAppRoleDenied("ALTER TABLE journal_entries DISABLE TRIGGER ALL");

        assertAppRoleDenied("UPDATE audit_log SET action = 'TAMPERED' WHERE id = " + rows.auditLogId());
        assertAppRoleDenied("DELETE FROM audit_log WHERE id = " + rows.auditLogId());
        assertAppRoleDenied("TRUNCATE TABLE audit_log");
        assertAppRoleDenied("ALTER TABLE audit_log DISABLE TRIGGER ALL");
    }

    @Test
    void ownerUpdateDeleteAndTruncateAreRejectedByTriggers() throws Exception {
        SeededProtectedRows rows = insertSampleProtectedRows();

        try (Connection ownerConn = TestDatabaseGuard.openOwnerConnection(environment)) {
            assertOwnerTriggerRejects(
                ownerConn,
                "UPDATE journal_entries SET amount_minor = 999 WHERE id = " + rows.journalEntryId(),
                "journal_entries",
                "UPDATE"
            );
            assertOwnerTriggerRejects(
                ownerConn,
                "DELETE FROM journal_entries WHERE id = " + rows.journalEntryId(),
                "journal_entries",
                "DELETE"
            );
            assertOwnerTriggerRejects(
                ownerConn,
                "TRUNCATE TABLE journal_entries",
                "journal_entries",
                "TRUNCATE"
            );

            assertOwnerTriggerRejects(
                ownerConn,
                "UPDATE audit_log SET action = 'TAMPERED' WHERE id = " + rows.auditLogId(),
                "audit_log",
                "UPDATE"
            );
            assertOwnerTriggerRejects(
                ownerConn,
                "DELETE FROM audit_log WHERE id = " + rows.auditLogId(),
                "audit_log",
                "DELETE"
            );
            assertOwnerTriggerRejects(
                ownerConn,
                "TRUNCATE TABLE audit_log",
                "audit_log",
                "TRUNCATE"
            );
        }
    }

    @Test
    void databaseConstraintTriggerRejectsUnbalancedTransaction() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            long txId;
            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO transactions (status, memo, created_by) VALUES ('POSTED', 'unbalanced', 'test') RETURNING id"
            )) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    txId = rs.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor) VALUES (?, ?, 'DEBIT', 500)"
            )) {
                ps.setLong(1, txId);
                ps.setLong(2, LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
                ps.executeUpdate();
            }

            assertThatThrownBy(conn::commit)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("at least 2 journal entries");
            conn.rollback();
        }
    }

    @Test
    void databaseConstraintTriggerRejectsMismatchedDebitAndCreditTotals() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            long destAccountId;
            try (PreparedStatement ps = conn.prepareStatement(
                """
                INSERT INTO accounts (account_type, currency, owner_client_id, status, is_system, allow_negative)
                VALUES ('CUSTOMER_WALLET', 'USD', 'test-client', 'ACTIVE', FALSE, FALSE)
                RETURNING id
                """
            )) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    destAccountId = rs.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO account_balances (account_id, balance_minor, version) VALUES (?, 0, 0)"
            )) {
                ps.setLong(1, destAccountId);
                ps.executeUpdate();
            }

            long txId;
            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO transactions (status, memo, created_by) VALUES ('POSTED', 'mismatched', 'test') RETURNING id"
            )) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    txId = rs.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor) VALUES (?, ?, 'DEBIT', 500)"
            )) {
                ps.setLong(1, txId);
                ps.setLong(2, LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor) VALUES (?, ?, 'CREDIT', 400)"
            )) {
                ps.setLong(1, txId);
                ps.setLong(2, destAccountId);
                ps.executeUpdate();
            }

            assertThatThrownBy(conn::commit)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("unbalanced");
            conn.rollback();
        }
    }

    private SeededProtectedRows insertSampleProtectedRows() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                long destAccountId;
                try (PreparedStatement ps = conn.prepareStatement(
                    """
                    INSERT INTO accounts (account_type, currency, owner_client_id, status, is_system, allow_negative)
                    VALUES ('CUSTOMER_WALLET', 'USD', 'test-client', 'ACTIVE', FALSE, FALSE)
                    RETURNING id
                    """
                )) {
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        destAccountId = rs.getLong(1);
                    }
                }

                long txId;
                try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO transactions (status, memo, created_by) VALUES ('POSTED', 'seed', 'test') RETURNING id"
                )) {
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        txId = rs.getLong(1);
                    }
                }

                long entryId;
                try (PreparedStatement ps = conn.prepareStatement(
                    """
                    INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor)
                    VALUES (?, ?, 'DEBIT', 100)
                    RETURNING id
                    """
                )) {
                    ps.setLong(1, txId);
                    ps.setLong(2, LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        entryId = rs.getLong(1);
                    }
                }

                try (PreparedStatement ps = conn.prepareStatement(
                    """
                    INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor)
                    VALUES (?, ?, 'CREDIT', 100)
                    """
                )) {
                    ps.setLong(1, txId);
                    ps.setLong(2, destAccountId);
                    ps.executeUpdate();
                }

                try (PreparedStatement ps = conn.prepareStatement(
                    """
                    INSERT INTO account_balances (account_id, balance_minor, version)
                    VALUES (?, 100, 0)
                    """
                )) {
                    ps.setLong(1, destAccountId);
                    ps.executeUpdate();
                }

                long auditId;
                try (PreparedStatement ps = conn.prepareStatement(
                    """
                    INSERT INTO audit_log (actor, action, entity_type, entity_id, request_id)
                    VALUES ('test-client', 'TEST_SEED', 'TRANSACTION', ?, 'req-1')
                    RETURNING id
                    """
                )) {
                    ps.setString(1, String.valueOf(txId));
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        auditId = rs.getLong(1);
                    }
                }

                conn.commit();
                return new SeededProtectedRows(entryId, auditId);
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            }
        }
    }

    private void assertAppRoleDenied(String sql) {
        assertThatThrownBy(() -> jdbcTemplate.execute(sql))
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(ex.getCause())
                .isInstanceOf(SQLException.class)
                .satisfies(sqlEx -> assertThat(((SQLException) sqlEx).getSQLState()).isEqualTo("42501")));
    }

    private void assertOwnerTriggerRejects(Connection ownerConn, String sql, String tableName, String operation) {
        assertThatThrownBy(() -> {
            try (Statement st = ownerConn.createStatement()) {
                st.execute(sql);
            }
        })
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("Table " + tableName + " is immutable; " + operation + " is not allowed");
    }

    private record SeededProtectedRows(long journalEntryId, long auditLogId) {
    }
}
