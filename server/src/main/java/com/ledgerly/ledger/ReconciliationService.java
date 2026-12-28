package com.ledgerly.ledger;

import com.ledgerly.audit.AuditRecordCommand;
import com.ledgerly.audit.AuditService;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Runs read-only snapshot reconciliation and records an immutable audit row per run.
 */
@Service
public class ReconciliationService {

    private static final int MAX_ACTOR_LENGTH = 128;

    private final ReconciliationSnapshotReader snapshotReader;
    private final AuditService auditService;

    public ReconciliationService(ReconciliationSnapshotReader snapshotReader, AuditService auditService) {
        this.snapshotReader = snapshotReader;
        this.auditService = auditService;
    }

    public ReconciliationReport reconcile(String actor, String requestId) {
        if (actor == null || actor.isBlank()) {
            throw new InvalidLedgerRequestException("actor must not be blank");
        }
        if (actor.length() > MAX_ACTOR_LENGTH) {
            throw new InvalidLedgerRequestException("actor exceeds max length " + MAX_ACTOR_LENGTH);
        }

        ReconciliationReport report = snapshotReader.readSnapshot();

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

        return report;
    }
}
