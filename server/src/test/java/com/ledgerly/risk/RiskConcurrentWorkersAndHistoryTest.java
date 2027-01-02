package com.ledgerly.risk;

import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.CreateAccountCommand;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.LedgerService;
import com.ledgerly.ledger.OutboxService;
import com.ledgerly.ledger.ReverseTransactionCommand;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.ledger.TransferCommand;
import com.ledgerly.support.TestDatabaseGuard;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "ledgerly.risk.outbox.schedule-enabled=false",
    "ledgerly.risk.outbox.async-enabled=false"
})
class RiskConcurrentWorkersAndHistoryTest {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private RiskOutboxConsumer outboxConsumer;

    @Autowired
    private RiskScoringService riskScoringService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private Environment environment;

    @Test
    void concurrentWorkersStartOnlyWhenAllEventsArePendingWithAsyncAndSchedulerDisabled() throws Exception {
        AccountResult src = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-np-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-np-2")
        );

        ledgerService.transfer(new TransferCommand(
            "admin", "idemp-npf-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 500_000L, "fund", "req-np-3"
        ));
        outboxConsumer.processPendingBatch(50);

        List<Long> txIds = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            TransactionResult tx = ledgerService.transfer(new TransferCommand(
                "admin", "idemp-np-" + i + "-" + UUID.randomUUID(),
                src.id(), dst.id(), 1_000L, "pure-sync-worker-" + i, "req-np-tx-" + i
            ));
            txIds.add(tx.id());
        }

        // Inject 2 duplicate TRANSFER_POSTED outbox events for txIds[0]
        long duplicateTxId = txIds.getFirst();
        outboxService.enqueue("TRANSACTION", String.valueOf(duplicateTxId), "TRANSFER_POSTED", Map.of("transactionId", duplicateTxId));
        outboxService.enqueue("TRANSACTION", String.valueOf(duplicateTxId), "TRANSFER_POSTED", Map.of("transactionId", duplicateTxId));

        String[] txIdStrings = txIds.stream().map(String::valueOf).toArray(String[]::new);
        Integer pendingBeforeWorkers = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM outbox_events WHERE status = 'PENDING' AND aggregate_id = ANY (?)",
            Integer.class,
            (Object) txIdStrings
        );
        Integer assessmentsBeforeWorkers = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM risk_assessments WHERE transaction_id = ANY (?)",
            Integer.class,
            (Object) txIds.toArray(Long[]::new)
        );

        // Guaranteed all 14 events are PENDING and 0 assessments exist before concurrent workers start
        assertThat(pendingBeforeWorkers).isEqualTo(14);
        assertThat(assessmentsBeforeWorkers).isZero();

        int workerCount = 10;
        CountDownLatch ready = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        try {
            List<Callable<Integer>> workers = IntStream.range(0, workerCount)
                .<Callable<Integer>>mapToObj(w -> () -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return outboxConsumer.processPendingBatch(50);
                })
                .toList();
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> w : workers) {
                futures.add(pool.submit(w));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int totalClaimed = 0;
            for (Future<Integer> future : futures) {
                totalClaimed += future.get(30, TimeUnit.SECONDS);
            }
            assertThat(totalClaimed).isEqualTo(14);
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }

        for (Long txId : txIds) {
            Integer assessmentsForTx = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM risk_assessments WHERE transaction_id = ?",
                Integer.class,
                txId
            );
            assertThat(assessmentsForTx).isEqualTo(1);
        }

        Integer nonProcessed = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM outbox_events WHERE status <> 'PROCESSED' AND aggregate_id = ANY (?)",
            Integer.class,
            (Object) txIdStrings
        );
        assertThat(nonProcessed).isZero();
    }

    @Test
    void twentyConcurrentTransfersFromOneAccountRecordExactVelocitiesOneToTwentyAndRescoreIdentically() throws Exception {
        AccountResult src = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-v20-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-v20-2")
        );

        ledgerService.transfer(new TransferCommand(
            "admin", "idemp-v20f-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 1_000_000L, "fund", "req-v20-3"
        ));
        outboxConsumer.processPendingBatch(50);

        int transferCount = 20;
        CountDownLatch ready = new CountDownLatch(transferCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(transferCount);
        List<Long> txIds = new ArrayList<>();
        try {
            List<Callable<Long>> transfers = IntStream.range(0, transferCount)
                .<Callable<Long>>mapToObj(i -> () -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return ledgerService.transfer(new TransferCommand(
                        "admin",
                        "idemp-v20-" + i + "-" + UUID.randomUUID(),
                        src.id(),
                        dst.id(),
                        1_000L,
                        "concurrent-20-" + i,
                        "req-v20-t-" + i
                    )).id();
                })
                .toList();
            List<Future<Long>> futures = transfers.stream().map(pool::submit).toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<Long> f : futures) {
                txIds.add(f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }

        Collections.sort(txIds);
        assertThat(txIds).hasSize(20);

        // Drain all 20 outbox events
        int drained = outboxConsumer.processPendingBatch(50);
        assertThat(drained).isEqualTo(20);

        Map<Long, RiskAssessmentResult> originalByTx = new LinkedHashMap<>();
        List<Integer> recordedVelocities = new ArrayList<>();
        for (Long txId : txIds) {
            RiskAssessmentResult assessment = loadAssessment(txId);
            originalByTx.put(txId, assessment);
            recordedVelocities.add(((Number) assessment.signals().get("velocityCount")).intValue());
        }

        List<Integer> expectedVelocities = IntStream.rangeClosed(1, 20).boxed().toList();
        assertThat(recordedVelocities).containsExactlyElementsOf(expectedVelocities);

        // Clear assessments via DB owner and rescore later (in reverse tx order) -> signals & scores must match identically
        try (Connection ownerConn = TestDatabaseGuard.openOwnerConnection(environment)) {
            try (PreparedStatement delReviews = ownerConn.prepareStatement(
                "DELETE FROM review_items WHERE transaction_id = ANY (?)"
            )) {
                delReviews.setArray(1, ownerConn.createArrayOf("bigint", txIds.toArray(Long[]::new)));
                delReviews.executeUpdate();
            }
            try (PreparedStatement delAssessments = ownerConn.prepareStatement(
                "DELETE FROM risk_assessments WHERE transaction_id = ANY (?)"
            )) {
                delAssessments.setArray(1, ownerConn.createArrayOf("bigint", txIds.toArray(Long[]::new)));
                delAssessments.executeUpdate();
            }
        }

        List<Long> reverseOrder = new ArrayList<>(txIds);
        Collections.reverse(reverseOrder);
        for (Long txId : reverseOrder) {
            RiskAssessmentResult rescored = riskScoringService.assessAndRecord(txId);
            RiskAssessmentResult original = originalByTx.get(txId);
            assertThat(rescored.score()).isEqualTo(original.score());
            assertThat(rescored.riskLevel()).isEqualTo(original.riskLevel());
            assertThat(rescored.signals()).isEqualTo(original.signals());
        }
    }

    @Test
    void reversalNeverCreatesReviewItemEvenForHighRiskOriginalOrDirectScoring() {
        AccountResult src = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-rev-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-rev-2")
        );

        ledgerService.transfer(new TransferCommand(
            "admin", "idemp-rev-f-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 1_000_000L, "fund", "req-rev-3"
        ));
        ledgerService.transfer(new TransferCommand(
            "admin", "idemp-rev-fd-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, dst.id(), 50_000L, "fund-dst", "req-rev-4"
        ));
        outboxConsumer.processPendingBatch(50);

        // Give dst a small outgoing history (~$20) before 02:00Z so a $5,000 debit on reversal would have extreme z-score
        AccountResult merchant = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-rev-5")
        );
        for (int i = 0; i < 4; i++) {
            TransactionResult dstHist = ledgerService.transfer(new TransferCommand(
                "admin", "idemp-rev-dh-" + i + "-" + UUID.randomUUID(),
                dst.id(), merchant.id(), 2_000L, "small-dst-" + i, "req-rev-dh-" + i
            ));
            jdbcTemplate.update(
                "UPDATE transactions SET created_at = ? WHERE id = ?",
                Timestamp.from(Instant.parse("2026-12-21T12:00:00Z").plusSeconds(i * 60L)),
                dstHist.id()
            );
        }

        // High-risk $5,000 round transfer burst from src -> dst + late-night timestamps before 02:00Z
        for (int i = 0; i < 3; i++) {
            TransactionResult srcBurst = ledgerService.transfer(new TransferCommand(
                "admin", "idemp-rev-sb-" + i + "-" + UUID.randomUUID(),
                src.id(), merchant.id(), 10_000L, "burst-" + i, "req-rev-sb-" + i
            ));
            jdbcTemplate.update(
                "UPDATE transactions SET created_at = ? WHERE id = ?",
                Timestamp.from(Instant.parse("2026-12-28T01:55:00Z").plusSeconds(i * 60L)),
                srcBurst.id()
            );
        }
        TransactionResult highOriginal = ledgerService.transfer(new TransferCommand(
            "admin", "idemp-rev-hi-" + UUID.randomUUID(),
            src.id(), dst.id(), 500_000L, "high-risk-original", "req-rev-hi"
        ));
        jdbcTemplate.update(
            "UPDATE transactions SET created_at = ? WHERE id = ?",
            Timestamp.from(Instant.parse("2026-12-28T02:00:00Z")),
            highOriginal.id()
        );
        outboxConsumer.processPendingBatch(50);

        RiskAssessmentResult originalRisk = loadAssessment(highOriginal.id());
        assertThat(originalRisk.riskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(countReviewItemsForTx(highOriginal.id())).isEqualTo(1);

        // Reverse original as ADMIN and move reversal created_at to 02:10Z too
        TransactionResult reversal = ledgerService.reverseTransaction(
            new ReverseTransactionCommand(highOriginal.id(), "admin", "reverse high risk tx", "req-rev-do")
        );
        jdbcTemplate.update(
            "UPDATE transactions SET created_at = ? WHERE id = ?",
            Timestamp.from(Instant.parse("2026-12-28T02:10:00Z")),
            reversal.id()
        );

        // 1. Outbox consumer handles TRANSACTION_REVERSED cleanly and creates 0 review items
        outboxConsumer.processPendingBatch(50);
        assertThat(countReviewItemsForTx(reversal.id())).isZero();

        // 2. Direct RiskScoringService invocation on a reversal transaction must also NEVER create a review item
        riskScoringService.assessAndRecord(reversal.id());
        assertThat(countReviewItemsForTx(reversal.id())).isZero();
    }

    private RiskAssessmentResult loadAssessment(long txId) {
        return jdbcTemplate.queryForObject(
            "SELECT id, transaction_id, score, risk_level, signals::text AS signals_json, reasons::text AS reasons_json, assessed_at FROM risk_assessments WHERE transaction_id = ?",
            (rs, rowNum) -> {
                Map<String, Object> signals = objectMapper.readValue(rs.getString("signals_json"), MAP_TYPE);
                List<String> reasons = objectMapper.readValue(rs.getString("reasons_json"), new TypeReference<>() {});
                return new RiskAssessmentResult(
                    rs.getLong("id"),
                    rs.getLong("transaction_id"),
                    rs.getInt("score"),
                    RiskLevel.valueOf(rs.getString("risk_level")),
                    signals,
                    reasons,
                    rs.getObject("assessed_at", java.time.OffsetDateTime.class).toInstant()
                );
            },
            txId
        );
    }

    private int countReviewItemsForTx(long txId) {
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM review_items WHERE transaction_id = ?",
            Integer.class,
            txId
        );
        return count == null ? 0 : count;
    }
}
