package com.ledgerly.ledger;

import com.ledgerly.ledger.ReconciliationReport.BalanceMismatch;
import com.ledgerly.ledger.ReconciliationReport.MissingBalanceRow;
import com.ledgerly.ledger.ReconciliationReport.UnbalancedTransaction;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads all reconciliation checks within a single PostgreSQL {@code REPEATABLE READ READ ONLY}
 * transaction snapshot so concurrent transfers never cause false mismatches.
 */
@Component
public class ReconciliationSnapshotReader {

    private static final String ACCOUNT_RECONCILIATION_SQL =
        """
        SELECT a.id,
               a.currency,
               a.is_system,
               ab.account_id AS balance_account_id,
               ab.balance_minor AS cached_balance_minor,
               COALESCE(SUM(CASE WHEN je.direction = 'CREDIT' THEN je.amount_minor
                                 WHEN je.direction = 'DEBIT'  THEN -je.amount_minor
                                 ELSE 0 END), 0) AS recomputed_balance_minor
          FROM accounts a
          LEFT JOIN account_balances ab ON ab.account_id = a.id
          LEFT JOIN journal_entries je ON je.account_id = a.id
         GROUP BY a.id, a.currency, a.is_system, ab.account_id, ab.balance_minor
         ORDER BY a.id
        """;

    private static final String UNBALANCED_TRANSACTIONS_SQL =
        """
        SELECT t.id AS transaction_id,
               COUNT(je.id) AS entry_count,
               COALESCE(SUM(CASE WHEN je.direction = 'DEBIT'  THEN je.amount_minor ELSE 0 END), 0) AS debit_total_minor,
               COALESCE(SUM(CASE WHEN je.direction = 'CREDIT' THEN je.amount_minor ELSE 0 END), 0) AS credit_total_minor
          FROM transactions t
          LEFT JOIN journal_entries je ON je.transaction_id = t.id
         GROUP BY t.id
        HAVING COUNT(je.id) < 2
            OR COALESCE(SUM(CASE WHEN je.direction = 'DEBIT'  THEN je.amount_minor ELSE 0 END), 0)
               <> COALESCE(SUM(CASE WHEN je.direction = 'CREDIT' THEN je.amount_minor ELSE 0 END), 0)
         ORDER BY t.id
        """;

    private static final String TRANSACTION_COUNT_SQL = "SELECT COUNT(*) FROM transactions";

    private final DataSource dataSource;

    public ReconciliationSnapshotReader(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public ReconciliationReport readSnapshot() {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            boolean originalReadOnly = conn.isReadOnly();
            int originalIsolation = conn.getTransactionIsolation();

            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                AccountCheckResult accountCheck = checkAccounts(conn);
                List<UnbalancedTransaction> unbalanced = findUnbalancedTransactions(conn);
                int txCount = countTransactions(conn);
                conn.commit();

                boolean clean = accountCheck.balanceMismatches().isEmpty()
                    && accountCheck.missingBalanceRows().isEmpty()
                    && unbalanced.isEmpty();

                return new ReconciliationReport(
                    clean,
                    accountCheck.accountsChecked(),
                    txCount,
                    accountCheck.systemFundingBalanceMinor(),
                    accountCheck.totalLedgerBalanceMinor(),
                    accountCheck.balanceMismatches(),
                    accountCheck.missingBalanceRows(),
                    unbalanced,
                    Instant.now().truncatedTo(ChronoUnit.MICROS)
                );
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setTransactionIsolation(originalIsolation);
                conn.setReadOnly(originalReadOnly);
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to execute reconciliation snapshot", ex);
        }
    }

    private AccountCheckResult checkAccounts(Connection conn) throws SQLException {
        int accountsChecked = 0;
        long systemFundingBalance = 0L;
        long totalLedgerBalance = 0L;
        List<BalanceMismatch> mismatches = new ArrayList<>();
        List<MissingBalanceRow> missingRows = new ArrayList<>();

        try (PreparedStatement ps = conn.prepareStatement(ACCOUNT_RECONCILIATION_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                accountsChecked++;
                long accountId = rs.getLong("id");
                String currency = rs.getString("currency");
                boolean isSystem = rs.getBoolean("is_system");
                Long balanceAccountId = rs.getObject("balance_account_id", Long.class);
                long cached = rs.getLong("cached_balance_minor");
                BigDecimal recomputedDecimal = rs.getBigDecimal("recomputed_balance_minor");
                long recomputed = recomputedDecimal == null ? 0L : recomputedDecimal.longValueExact();

                totalLedgerBalance = Math.addExact(totalLedgerBalance, recomputed);
                if (accountId == LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID) {
                    systemFundingBalance = recomputed;
                }

                if (balanceAccountId == null) {
                    if (!isSystem) {
                        missingRows.add(new MissingBalanceRow(accountId, currency, recomputed));
                    }
                } else if (cached != recomputed) {
                    mismatches.add(new BalanceMismatch(accountId, currency, cached, recomputed));
                }
            }
        }

        return new AccountCheckResult(
            accountsChecked,
            systemFundingBalance,
            totalLedgerBalance,
            mismatches,
            missingRows
        );
    }

    private List<UnbalancedTransaction> findUnbalancedTransactions(Connection conn) throws SQLException {
        List<UnbalancedTransaction> unbalanced = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(UNBALANCED_TRANSACTIONS_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                unbalanced.add(new UnbalancedTransaction(
                    rs.getLong("transaction_id"),
                    rs.getLong("entry_count"),
                    rs.getBigDecimal("debit_total_minor").longValueExact(),
                    rs.getBigDecimal("credit_total_minor").longValueExact()
                ));
            }
        }
        return unbalanced;
    }

    private int countTransactions(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(TRANSACTION_COUNT_SQL);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private record AccountCheckResult(
        int accountsChecked,
        long systemFundingBalanceMinor,
        long totalLedgerBalanceMinor,
        List<BalanceMismatch> balanceMismatches,
        List<MissingBalanceRow> missingBalanceRows
    ) {
    }
}
