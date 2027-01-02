package com.ledgerly.risk;

import com.ledgerly.ledger.AccountBalanceResult;
import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.CreateAccountCommand;
import com.ledgerly.ledger.InsufficientFundsException;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.LedgerService;
import com.ledgerly.ledger.OutboxService;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.ledger.TransferCommand;
import com.ledgerly.security.UserRepository;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestSecurityCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.core.type.TypeReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "ledgerly.risk.outbox.schedule-enabled=false",
    "ledgerly.risk.outbox.async-enabled=true",
    "ledgerly.risk.outbox.max-attempts=3",
    "ledgerly.risk.outbox.retry-delay-ms=5000",
    "ledgerly.risk.outbox.batch-size=50"
})
class RiskOutboxAndAsyncTest {

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        MutableClock testOutboxClock() {
            return new MutableClock(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private MutableClock outboxClock;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private RiskOutboxConsumer outboxConsumer;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @MockitoSpyBean
    private RiskScoringService riskScoringService;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @AfterEach
    void resetSpy() {
        Mockito.reset(riskScoringService);
    }

    @Test
    void rolledBackTransferProducesNoOutboxEventOrAssessment() {
        TestAuthClient.ensureClientUser(userRepository, "client-default");
        AccountResult emptyWallet = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-default", "admin-seed", "req-rb-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-default", "admin-seed", "req-rb-2")
        );

        long outboxBefore = countRows("outbox_events");
        long assessmentsBefore = countRows("risk_assessments");

        assertThatThrownBy(() -> ledgerService.transfer(new TransferCommand(
            "client-default",
            "idemp-rb-" + UUID.randomUUID(),
            emptyWallet.id(),
            dst.id(),
            5_000L,
            "should rollback",
            "req-rb-3"
        ))).isInstanceOf(InsufficientFundsException.class);

        outboxConsumer.processPendingBatch();

        assertThat(countRows("outbox_events")).isEqualTo(outboxBefore);
        assertThat(countRows("risk_assessments")).isEqualTo(assessmentsBefore);
    }

    @Test
    void failingAndSlowOutboxConsumerNeverBlocksOrRollsBackTransferAndRetriesAfterBackoff() throws Exception {
        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );

        TestAuthClient.ensureClientUser(userRepository, "admin-seed");
        AccountResult src = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "admin-seed", "admin-seed", "req-fc-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "admin-seed", "admin-seed", "req-fc-2")
        );

        // Drain any prior pending outbox events cleanly first
        drainAsyncAndPoll(outboxConsumer);

        ledgerService.transfer(new TransferCommand(
            "admin-seed", "idemp-fund-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 100_000L, "fund", "req-fc-3"
        ));
        drainAsyncAndPoll(outboxConsumer);

        // Shift test clock ahead of DB wall clock to verify enqueue + consumer use one consistent Clock source
        outboxClock.advance(Duration.ofSeconds(30));
        Instant expectedEnqueuedAt = outboxClock.instant();

        // Make consumer sleep 250ms then fail
        CountDownLatch failureRecordedLatch = new CountDownLatch(1);
        doAnswer(invocation -> {
            try {
                Thread.sleep(250);
                throw new RuntimeException("simulated risk scorer outage");
            } finally {
                failureRecordedLatch.countDown();
            }
        }).when(riskScoringService).assessAndRecord(anyLong());

        HttpResponse<String> response = postTransferHttp(adminToken, src.id(), dst.id(), 20_000L);
        assertThat(response.statusCode()).isEqualTo(201);
        TransactionResult tx = objectMapper.readValue(response.body(), TransactionResult.class);

        // Wait for async after-commit listener attempt to finish
        assertThat(failureRecordedLatch.await(10, TimeUnit.SECONDS)).isTrue();
        // Give the failure-recording Tx3 brief moment to commit
        waitUntilOutboxAttemptsAtLeast(tx.id(), 1);

        // Transfer remains committed with intact balances despite consumer failure
        AccountBalanceResult srcBalance = ledgerService.getAccountBalance(src.id());
        AccountBalanceResult dstBalance = ledgerService.getAccountBalance(dst.id());
        assertThat(srcBalance.balanceMinor()).isEqualTo(80_000L);
        assertThat(dstBalance.balanceMinor()).isEqualTo(20_000L);

        Map<String, Object> outboxRow = jdbcTemplate.queryForMap(
            """
            SELECT status, attempts, last_error, processed_at, created_at, next_attempt_at
              FROM outbox_events
             WHERE aggregate_id = ?
             ORDER BY id DESC
             LIMIT 1
            """,
            String.valueOf(tx.id())
        );
        assertThat(outboxRow.get("status")).isEqualTo("PENDING");
        assertThat(((Number) outboxRow.get("attempts")).intValue()).isEqualTo(1);
        assertThat((String) outboxRow.get("last_error")).contains("simulated risk scorer outage");
        assertThat(outboxRow.get("processed_at")).isNull();
        Instant createdAt = ((Timestamp) outboxRow.get("created_at")).toInstant();
        Instant nextAttemptAt = ((Timestamp) outboxRow.get("next_attempt_at")).toInstant();
        assertThat(createdAt).isEqualTo(expectedEnqueuedAt);
        assertThat(nextAttemptAt).isEqualTo(expectedEnqueuedAt.plusMillis(5000));
        assertThat(countAssessmentsForTx(tx.id())).isZero();

        // Immediate poll respects retry backoff
        assertThat(outboxConsumer.processNextPendingEvent()).isFalse();

        // Advance clock past 5000ms retry delay and heal scorer -> retry succeeds
        Mockito.reset(riskScoringService);
        outboxClock.advance(Duration.ofSeconds(6));
        outboxConsumer.processPendingBatch();

        Map<String, Object> processedRow = jdbcTemplate.queryForMap(
            "SELECT status, attempts, last_error, processed_at FROM outbox_events WHERE aggregate_id = ? ORDER BY id DESC LIMIT 1",
            String.valueOf(tx.id())
        );
        assertThat(processedRow.get("status")).isEqualTo("PROCESSED");
        assertThat(((Number) processedRow.get("attempts")).intValue()).isEqualTo(2);
        assertThat(processedRow.get("last_error")).isNull();
        assertThat(processedRow.get("processed_at")).isNotNull();
        assertThat(countAssessmentsForTx(tx.id())).isEqualTo(1);
    }

    @Test
    void exhaustedRetriesTransitionOutboxEventToFailedWithoutAffectingLedger() {
        TestAuthClient.ensureClientUser(userRepository, "admin-seed");
        AccountResult src = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "admin-seed", "admin-seed", "req-ex-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "admin-seed", "admin-seed", "req-ex-2")
        );
        drainAsyncAndPoll(outboxConsumer);

        ledgerService.transfer(new TransferCommand(
            "admin-seed", "idemp-exf-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 50_000L, "fund", "req-ex-3"
        ));
        drainAsyncAndPoll(outboxConsumer);

        // Drain async listener effect carefully by doing transfer with failing spy, then driving remaining retries synchronously
        doThrow(new IllegalStateException("permanent scorer failure"))
            .when(riskScoringService).assessAndRecord(anyLong());

        TransactionResult tx = ledgerService.transfer(new TransferCommand(
            "admin-seed", "idemp-ex-" + UUID.randomUUID(),
            src.id(), dst.id(), 10_000L, "will fail outbox", "req-ex-4"
        ));

        // Wait for async listener attempt 1
        waitUntilOutboxAttemptsAtLeast(tx.id(), 1);

        // Drive attempts 2 and 3 (max-attempts = 3)
        outboxClock.advance(Duration.ofSeconds(6));
        assertThat(outboxConsumer.processNextPendingEvent()).isTrue();
        outboxClock.advance(Duration.ofSeconds(6));
        assertThat(outboxConsumer.processNextPendingEvent()).isTrue();

        Map<String, Object> failedRow = jdbcTemplate.queryForMap(
            "SELECT status, attempts, last_error, processed_at FROM outbox_events WHERE aggregate_id = ? ORDER BY id DESC LIMIT 1",
            String.valueOf(tx.id())
        );
        assertThat(failedRow.get("status")).isEqualTo("FAILED");
        assertThat(((Number) failedRow.get("attempts")).intValue()).isEqualTo(3);
        assertThat((String) failedRow.get("last_error")).contains("permanent scorer failure");
        assertThat(failedRow.get("processed_at")).isNotNull();
        assertThat(countAssessmentsForTx(tx.id())).isZero();

        // Ledger balance remains exact
        assertThat(ledgerService.getAccountBalance(src.id()).balanceMinor()).isEqualTo(40_000L);
        assertThat(ledgerService.getAccountBalance(dst.id()).balanceMinor()).isEqualTo(10_000L);
    }

    @Test
    void concurrentWorkersProcessEventsSafelyAndNeverCreateTwoAssessmentsForOneTransaction() throws Exception {
        TestAuthClient.ensureClientUser(userRepository, "admin-seed");
        AccountResult src = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "admin-seed", "admin-seed", "req-cw-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "admin-seed", "admin-seed", "req-cw-2")
        );
        drainAsyncAndPoll(outboxConsumer);

        ledgerService.transfer(new TransferCommand(
            "admin-seed", "idemp-cwf-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 500_000L, "fund", "req-cw-3"
        ));
        drainAsyncAndPoll(outboxConsumer);

        // Create 10 transfers with spy temporarily delaying so we insert duplicate outbox rows too and release workers cleanly
        List<Long> txIds = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            TransactionResult tx = ledgerService.transfer(new TransferCommand(
                "admin-seed", "idemp-cw-" + i + "-" + UUID.randomUUID(),
                src.id(), dst.id(), 10_000L, "concurrent-worker-test-" + i, "req-cwt-" + i
            ));
            txIds.add(tx.id());
        }

        // Also inject duplicate TRANSFER_POSTED outbox events for the first txId and verify at most 1 assessment ever exists
        long duplicateTxId = txIds.getFirst();
        outboxService.enqueue(
            "TRANSACTION",
            String.valueOf(duplicateTxId),
            "TRANSFER_POSTED",
            Map.of("transactionId", duplicateTxId)
        );
        outboxService.enqueue(
            "TRANSACTION",
            String.valueOf(duplicateTxId),
            "TRANSFER_POSTED",
            Map.of("transactionId", duplicateTxId)
        );

        int workerCount = 10;
        CountDownLatch ready = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int w = 0; w < workerCount; w++) {
                tasks.add(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return outboxConsumer.processPendingBatch(50);
                });
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<Integer> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS)).isNotNegative();
            }
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }

        // Wait briefly in case async executor still finishing, then drain
        drainAsyncAndPoll(outboxConsumer);

        for (Long txId : txIds) {
            assertThat(countAssessmentsForTx(txId)).isEqualTo(1);
            Integer reviewCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM review_items WHERE transaction_id = ?",
                Integer.class,
                txId
            );
            assertThat(reviewCount).isLessThanOrEqualTo(1);
        }

        Integer pendingOrFailed = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
              FROM outbox_events
             WHERE status <> 'PROCESSED'
               AND aggregate_id = ANY (?)
            """,
            Integer.class,
            (Object) txIds.stream().map(String::valueOf).toArray(String[]::new)
        );
        assertThat(pendingOrFailed).isZero();
    }

    @Test
    void adminCanListFailedOutboxEventsAndAuditRequeue() throws Exception {
        AccountResult src = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-req-1")
        );
        AccountResult dst = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-1", "admin", "req-req-2")
        );
        drainAsyncAndPoll(outboxConsumer);

        ledgerService.transfer(new TransferCommand(
            "admin", "idemp-rqf-" + UUID.randomUUID(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 80_000L, "fund", "req-req-3"
        ));
        drainAsyncAndPoll(outboxConsumer);

        doThrow(new IllegalStateException("downstream unavailable"))
            .when(riskScoringService).assessAndRecord(anyLong());

        TransactionResult tx = ledgerService.transfer(new TransferCommand(
            "admin", "idemp-rq-" + UUID.randomUUID(),
            src.id(), dst.id(), 12_000L, "requeue-target", "req-req-4"
        ));

        waitUntilOutboxAttemptsAtLeast(tx.id(), 1);
        outboxClock.advance(Duration.ofSeconds(6));
        assertThat(outboxConsumer.processNextPendingEvent()).isTrue();
        outboxClock.advance(Duration.ofSeconds(6));
        assertThat(outboxConsumer.processNextPendingEvent()).isTrue();

        Long failedEventId = jdbcTemplate.queryForObject(
            "SELECT id FROM outbox_events WHERE aggregate_id = ? AND status = 'FAILED' ORDER BY id DESC LIMIT 1",
            Long.class,
            String.valueOf(tx.id())
        );
        assertThat(failedEventId).isNotNull();

        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String analystToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "analyst", TestSecurityCredentials.ANALYST_PASSWORD
        );
        String clientToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "client", TestSecurityCredentials.CLIENT_PASSWORD
        );

        // Unauthenticated gets 401; CLIENT and ANALYST get 403
        assertThat(sendGet("/api/outbox/failed", null).statusCode()).isEqualTo(401);
        assertThat(sendGet("/api/outbox/failed", clientToken).statusCode()).isEqualTo(403);
        assertThat(sendGet("/api/outbox/failed", analystToken).statusCode()).isEqualTo(403);
        assertThat(sendPost("/api/outbox/" + failedEventId + "/requeue", clientToken, "req-c-rq").statusCode())
            .isEqualTo(403);
        assertThat(sendPost("/api/outbox/" + failedEventId + "/requeue", analystToken, "req-a-rq").statusCode())
            .isEqualTo(403);

        // ADMIN lists FAILED events
        HttpResponse<String> listResp = sendGet("/api/outbox/failed", adminToken);
        assertThat(listResp.statusCode()).isEqualTo(200);
        List<Map<String, Object>> failedList = objectMapper.readValue(listResp.body(), new TypeReference<>() {});
        assertThat(failedList)
            .anySatisfy(item -> {
                assertThat(((Number) item.get("id")).longValue()).isEqualTo(failedEventId);
                assertThat(item.get("status")).isEqualTo("FAILED");
                assertThat(((Number) item.get("attempts")).intValue()).isEqualTo(3);
                assertThat((String) item.get("lastError")).contains("downstream unavailable");
            });

        // ADMIN requeues -> PENDING, attempts=0, audited
        Instant requeueClockTime = outboxClock.instant();
        HttpResponse<String> requeueResp = sendPost(
            "/api/outbox/" + failedEventId + "/requeue",
            adminToken,
            "req-admin-rq"
        );
        assertThat(requeueResp.statusCode()).isEqualTo(200);
        Map<String, Object> requeued = objectMapper.readValue(requeueResp.body(), new TypeReference<>() {});
        assertThat(requeued.get("status")).isEqualTo("PENDING");
        assertThat(((Number) requeued.get("attempts")).intValue()).isZero();
        assertThat(requeued.get("lastError")).isNull();
        assertThat(requeued.get("processedAt")).isNull();

        Instant dbNextAttempt = jdbcTemplate.queryForObject(
            "SELECT next_attempt_at FROM outbox_events WHERE id = ?",
            (rs, rowNum) -> rs.getObject("next_attempt_at", OffsetDateTime.class).toInstant(),
            failedEventId
        );
        assertThat(dbNextAttempt).isEqualTo(requeueClockTime);

        Map<String, Object> auditRow = jdbcTemplate.queryForMap(
            """
            SELECT actor, action, request_id, details::text AS details_json
              FROM audit_log
             WHERE entity_type = 'OUTBOX_EVENT'
               AND entity_id = ?
            """,
            String.valueOf(failedEventId)
        );
        assertThat(auditRow.get("actor")).isEqualTo("admin");
        assertThat(auditRow.get("action")).isEqualTo("OUTBOX_EVENT_REQUEUED");
        assertThat(auditRow.get("request_id")).isEqualTo("req-admin-rq");

        // Requeuing a non-FAILED event returns 409
        assertThat(sendPost("/api/outbox/" + failedEventId + "/requeue", adminToken, "req-dup-rq").statusCode())
            .isEqualTo(409);

        // Once healthy, processing succeeds and leaves no FAILED events for this id
        Mockito.reset(riskScoringService);
        outboxConsumer.processPendingBatch();
        String finalStatus = jdbcTemplate.queryForObject(
            "SELECT status FROM outbox_events WHERE id = ?",
            String.class,
            failedEventId
        );
        assertThat(finalStatus).isEqualTo("PROCESSED");
        assertThat(countAssessmentsForTx(tx.id())).isEqualTo(1);
    }

    private HttpResponse<String> sendGet(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendPost(String path, String token, String requestId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (requestId != null) {
            builder.header("X-Request-Id", requestId);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void drainAsyncAndPoll(RiskOutboxConsumer consumer) {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            consumer.processPendingBatch(100);
            Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE status = 'PENDING'",
                Integer.class
            );
            if (remaining != null && remaining == 0) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void waitUntilOutboxAttemptsAtLeast(long txId, int minAttempts) {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            List<Integer> attempts = jdbcTemplate.queryForList(
                "SELECT attempts FROM outbox_events WHERE aggregate_id = ? ORDER BY id DESC LIMIT 1",
                Integer.class,
                String.valueOf(txId)
            );
            List<String> errors = jdbcTemplate.queryForList(
                "SELECT last_error FROM outbox_events WHERE aggregate_id = ? ORDER BY id DESC LIMIT 1",
                String.class,
                String.valueOf(txId)
            );
            if (!attempts.isEmpty() && attempts.getFirst() >= minAttempts && !errors.isEmpty() && errors.getFirst() != null) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("Timed out waiting for outbox attempt >= " + minAttempts + " on tx " + txId);
    }

    private HttpResponse<String> postTransferHttp(String token, long srcId, long dstId, long amountMinor) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/transfers"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token)
            .header("Idempotency-Key", "http-" + UUID.randomUUID())
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of(
                "sourceAccountId", srcId,
                "destinationAccountId", dstId,
                "amountMinor", amountMinor,
                "memo", "async-test"
            ))))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private long countRows(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }

    private int countAssessmentsForTx(long txId) {
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM risk_assessments WHERE transaction_id = ?",
            Integer.class,
            txId
        );
        return count == null ? 0 : count;
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
