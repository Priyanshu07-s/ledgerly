package com.ledgerly.ledger;

import com.ledgerly.audit.AuditRecordCommand;
import com.ledgerly.audit.AuditService;
import com.ledgerly.ledger.ReconciliationReport.BalanceMismatch;
import com.ledgerly.ledger.ReconciliationReport.MissingBalanceRow;
import com.ledgerly.ledger.ReconciliationReport.UnbalancedTransaction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Runs read-only snapshot reconciliation, persists the report for dashboard retrieval,
 * and records an immutable audit row per run (PRD L8, Section 8).
 */
@Service
public class ReconciliationService {

    private static final int MAX_ACTOR_LENGTH = 128;
    private static final TypeReference<List<BalanceMismatch>> MISMATCH_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<MissingBalanceRow>> MISSING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<UnbalancedTransaction>> UNBALANCED_LIST_TYPE = new TypeReference<>() {};

    private final ReconciliationSnapshotReader snapshotReader;
    private final AuditService auditService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public ReconciliationService(
        ReconciliationSnapshotReader snapshotReader,
        AuditService auditService,
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        PlatformTransactionManager transactionManager
    ) {
        this.snapshotReader = snapshotReader;
        this.auditService = auditService;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public ReconciliationReport reconcile(String actor, String requestId) {
        if (actor == null || actor.isBlank()) {
            throw new InvalidLedgerRequestException("actor must not be blank");
        }
        if (actor.length() > MAX_ACTOR_LENGTH) {
            throw new InvalidLedgerRequestException("actor exceeds max length " + MAX_ACTOR_LENGTH);
        }

        ReconciliationReport report = snapshotReader.readSnapshot();
        transactionTemplate.executeWithoutResult(status -> persistReportAndAudit(report, actor, requestId));
        return report;
    }

    @Transactional(readOnly = true)
    public ReconciliationReport getLatestReport() {
        List<ReconciliationReport> rows = jdbcTemplate.query(
            """
            SELECT clean, accounts_checked, transactions_checked,
                   system_funding_balance_minor, total_ledger_balance_minor,
                   balance_mismatches::text AS balance_mismatches_json,
                   missing_balance_rows::text AS missing_balance_rows_json,
                   unbalanced_transactions::text AS unbalanced_transactions_json,
                   ran_at
              FROM reconciliation_runs
             ORDER BY ran_at DESC, id DESC
             LIMIT 1
            """,
            (rs, rowNum) -> new ReconciliationReport(
                rs.getBoolean("clean"),
                rs.getInt("accounts_checked"),
                rs.getInt("transactions_checked"),
                rs.getLong("system_funding_balance_minor"),
                rs.getLong("total_ledger_balance_minor"),
                objectMapper.readValue(rs.getString("balance_mismatches_json"), MISMATCH_LIST_TYPE),
                objectMapper.readValue(rs.getString("missing_balance_rows_json"), MISSING_LIST_TYPE),
                objectMapper.readValue(rs.getString("unbalanced_transactions_json"), UNBALANCED_LIST_TYPE),
                rs.getObject("ran_at", OffsetDateTime.class).toInstant()
            )
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("No reconciliation run has been recorded yet");
        }
        return rows.getFirst();
    }

    private void persistReportAndAudit(ReconciliationReport report, String actor, String requestId) {
        jdbcTemplate.update(
            """
            INSERT INTO reconciliation_runs (
                clean, accounts_checked, transactions_checked,
                system_funding_balance_minor, total_ledger_balance_minor,
                balance_mismatches, missing_balance_rows, unbalanced_transactions,
                triggered_by, request_id, ran_at
            )
            VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?)
            """,
            report.clean(),
            report.accountsChecked(),
            report.transactionsChecked(),
            report.systemFundingBalanceMinor(),
            report.totalLedgerBalanceMinor(),
            objectMapper.writeValueAsString(report.balanceMismatches()),
            objectMapper.writeValueAsString(report.missingBalanceRows()),
            objectMapper.writeValueAsString(report.unbalancedTransactions()),
            actor,
            requestId,
            Timestamp.from(report.ranAt())
        );

        auditService.record(new AuditRecordCommand(
            actor,
            "RECONCILIATION_RUN",
            "LEDGER",
            "ledger",
            requestId,
            Map.of(
                "clean", report.clean(),
                "accountsChecked", report.accountsChecked(),
                "transactionsChecked", report.transactionsChecked(),
                "balanceMismatchCount", report.balanceMismatches().size(),
                "missingBalanceRowCount", report.missingBalanceRows().size(),
                "unbalancedTransactionCount", report.unbalancedTransactions().size()
            )
        ));
    }
}
