package com.ledgerly;

import com.ledgerly.ledger.AccountBalanceResult;
import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.TransactionResult;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.coyote.UpgradeProtocol;
import org.apache.coyote.http2.Http2Protocol;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatConnectorCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LedgerHttpAndConcurrencyTest {

    @TestConfiguration
    static class Http2TestConfig {
        @Bean
        @Order(Ordered.LOWEST_PRECEDENCE)
        TomcatConnectorCustomizer http2MaxStreamsCustomizer() {
            return connector -> {
                for (UpgradeProtocol protocol : connector.findUpgradeProtocols()) {
                    if (protocol instanceof Http2Protocol http2) {
                        http2.setMaxConcurrentStreams(2_000L);
                    }
                }
            };
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    void httpApiValidatesHeadersAndErrorBodiesNeverExposeBalances() throws Exception {
        AccountResult alice = createAccountHttp("http-alice", AccountType.CUSTOMER_WALLET, "USD");
        AccountResult bob = createAccountHttp("http-bob", AccountType.CUSTOMER_WALLET, "USD");
        assertThat(alice.ownerClientId()).isEqualTo("http-alice");

        // Missing X-Client-Id on account creation -> 400
        HttpResponse<String> missingClientOnAccount = postJson(
            "/api/accounts",
            Map.of(),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD")
        );
        assertThat(missingClientOnAccount.statusCode()).isEqualTo(400);

        // Fund alice with distinctive balance 777 so we can verify error bodies never leak it
        HttpResponse<String> fundResp = postTransferHttp(
            "admin",
            uniqueKey(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
            alice.id(),
            777L,
            "seed 777"
        );
        assertThat(fundResp.statusCode()).isEqualTo(201);

        // Missing Idempotency-Key -> 400
        HttpResponse<String> missingKey = postJson(
            "/api/transfers",
            Map.of("X-Client-Id", "http-alice"),
            Map.of("sourceAccountId", alice.id(), "destinationAccountId", bob.id(), "amountMinor", 10L)
        );
        assertThat(missingKey.statusCode()).isEqualTo(400);

        // Decimal amountMinor (10.99) -> 400 and changes nothing
        long txBeforeDecimal = tableCount("transactions");
        String decimalBody = """
            {"sourceAccountId": %d, "destinationAccountId": %d, "amountMinor": 10.99, "memo": "decimal"}
            """.formatted(alice.id(), bob.id());
        HttpResponse<String> decimalResp = sendPostJson(
            "/api/transfers",
            Map.of("X-Client-Id", "http-alice", "Idempotency-Key", uniqueKey()),
            decimalBody
        );
        assertThat(decimalResp.statusCode()).isEqualTo(400);
        assertThat(tableCount("transactions")).isEqualTo(txBeforeDecimal);
        assertThat(getBalanceHttp(alice.id()).balanceMinor()).isEqualTo(777L);
        assertThat(getBalanceHttp(bob.id()).balanceMinor()).isZero();

        // Insufficient funds -> 422 and error body must not include balance (777)
        HttpResponse<String> insufficient = postTransferHttp(
            "http-alice",
            uniqueKey(),
            alice.id(),
            bob.id(),
            900L,
            "too much"
        );
        assertThat(insufficient.statusCode()).isEqualTo(422);
        assertThat(insufficient.body()).doesNotContain("777");
        assertThat(insufficient.body().toLowerCase()).doesNotContain("balance");

        // Same Idempotency-Key with different body -> 422
        String key = uniqueKey();
        HttpResponse<String> first = postTransferHttp("http-alice", key, alice.id(), bob.id(), 100L, "m1");
        assertThat(first.statusCode()).isEqualTo(201);

        HttpResponse<String> mismatched = postTransferHttp("http-alice", key, alice.id(), bob.id(), 101L, "m1");
        assertThat(mismatched.statusCode()).isEqualTo(422);
        assertThat(mismatched.body()).doesNotContain("677");

        // GET balance endpoint
        AccountBalanceResult aliceBal = getBalanceHttp(alice.id());
        assertThat(aliceBal.balanceMinor()).isEqualTo(677L);
        assertThat(getBalanceHttp(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID).cachedVersion()).isNull();

        // Reverse without X-Client-Id -> 400 and leaves transaction POSTED
        TransactionResult posted = objectMapper.readValue(first.body(), TransactionResult.class);
        HttpResponse<String> missingClientOnReverse = postJson(
            "/api/transactions/" + posted.id() + "/reverse",
            Map.of(),
            Map.of("memo", "missing client")
        );
        assertThat(missingClientOnReverse.statusCode()).isEqualTo(400);
        assertThat(getBalanceHttp(alice.id()).balanceMinor()).isEqualTo(677L);
        assertThat(getBalanceHttp(bob.id()).balanceMinor()).isEqualTo(100L);

        // Reverse via HTTP -> 201, second reverse -> 409, missing tx -> 404
        HttpResponse<String> reversed = postJson(
            "/api/transactions/" + posted.id() + "/reverse",
            Map.of("X-Client-Id", "admin"),
            Map.of("memo", "http reversal")
        );
        assertThat(reversed.statusCode()).isEqualTo(201);

        HttpResponse<String> secondReverse = postJson(
            "/api/transactions/" + posted.id() + "/reverse",
            Map.of("X-Client-Id", "admin"),
            Map.of()
        );
        assertThat(secondReverse.statusCode()).isEqualTo(409);

        HttpResponse<String> missingTxReverse = postJson(
            "/api/transactions/999999/reverse",
            Map.of("X-Client-Id", "admin"),
            Map.of()
        );
        assertThat(missingTxReverse.statusCode()).isEqualTo(404);
    }

    @Test
    void concurrentThousandRetriesCreateOneTransactionAndIdenticalResponses() throws Exception {
        AccountResult alice = createAccountHttp("retry-alice", AccountType.CUSTOMER_WALLET, "USD");
        AccountResult bob = createAccountHttp("retry-bob", AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, alice.id(), 50_000L, "seed"
        ).statusCode()).isEqualTo(201);
        assertThat(getBalanceHttp(alice.id()).balanceMinor()).isEqualTo(50_000L);

        long txBefore = tableCount("transactions");
        long entriesBefore = tableCount("journal_entries");
        long auditBefore = tableCount("audit_log");
        long outboxBefore = tableCount("outbox_events");

        int threadCount = 1_000;
        String key = uniqueKey();
        String bodyJson = objectMapper.writeValueAsString(Map.of(
            "sourceAccountId", alice.id(),
            "destinationAccountId", bob.id(),
            "amountMinor", 1_000L,
            "memo", "1000-retries"
        ));

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        Set<String> distinctBodies = ConcurrentHashMap.newKeySet();
        AtomicInteger status201 = new AtomicInteger();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(threadCount);
            for (int i = 0; i < threadCount; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    HttpResponse<String> resp = sendPostJson(
                        "/api/transfers",
                        Map.of("X-Client-Id", "retry-alice", "Idempotency-Key", key),
                        bodyJson
                    );
                    assertThat(resp.statusCode()).isEqualTo(201);
                    status201.incrementAndGet();
                    distinctBodies.add(resp.body());
                    return null;
                }));
            }

            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        }

        System.out.printf(
            "[1000-RETRIES] threads=%d hikariPoolSize=%d status201=%d distinctResponses=%d%n",
            threadCount, hikariPoolSize(), status201.get(), distinctBodies.size()
        );

        assertThat(status201.get()).isEqualTo(threadCount);
        assertThat(distinctBodies).hasSize(1);
        assertThat(tableCount("transactions")).isEqualTo(txBefore + 1);
        assertThat(tableCount("journal_entries")).isEqualTo(entriesBefore + 2);
        assertThat(tableCount("audit_log")).isEqualTo(auditBefore + 1);
        assertThat(tableCount("outbox_events")).isEqualTo(outboxBefore + 1);
        assertThat(getBalanceHttp(alice.id()).balanceMinor()).isEqualTo(49_000L);
        assertThat(getBalanceHttp(bob.id()).balanceMinor()).isEqualTo(1_000L);
    }

    @Test
    void concurrentFiftyTransfersFromWalletHolding100SucceedsExactlyOnce() throws Exception {
        AccountResult wallet = createAccountHttp("w100-owner", AccountType.CUSTOMER_WALLET, "USD");
        AccountResult dest = createAccountHttp("w100-dest", AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, wallet.id(), 100L, "seed 100"
        ).statusCode()).isEqualTo(201);

        int threadCount = 50;
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger insufficientFunds = new AtomicInteger();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(threadCount);
            for (int i = 0; i < threadCount; i++) {
                String uniqueKey = uniqueKey();
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    HttpResponse<String> resp = postTransferHttp(
                        "w100-owner", uniqueKey, wallet.id(), dest.id(), 100L, "race-100"
                    );
                    if (resp.statusCode() == 201) {
                        succeeded.incrementAndGet();
                    } else {
                        assertThat(resp.statusCode()).isEqualTo(422);
                        assertThat(resp.body()).doesNotContain("\"balance\"");
                        insufficientFunds.incrementAndGet();
                    }
                    return null;
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }

        System.out.printf(
            "[WALLET-100-RACE] threads=%d hikariPoolSize=%d succeeded201=%d rejected422=%d%n",
            threadCount, hikariPoolSize(), succeeded.get(), insufficientFunds.get()
        );

        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(insufficientFunds.get()).isEqualTo(threadCount - 1);
        assertThat(getBalanceHttp(wallet.id()).balanceMinor()).isZero();
        assertThat(getBalanceHttp(dest.id()).balanceMinor()).isEqualTo(100L);
    }

    @Test
    void concurrentReversalsOfOneTransactionSucceedsExactlyOnce() throws Exception {
        AccountResult alice = createAccountHttp("rev-alice", AccountType.CUSTOMER_WALLET, "USD");
        AccountResult bob = createAccountHttp("rev-bob", AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, alice.id(), 1_000L, "seed"
        ).statusCode()).isEqualTo(201);

        HttpResponse<String> txResp = postTransferHttp("rev-alice", uniqueKey(), alice.id(), bob.id(), 400L, "to-reverse");
        assertThat(txResp.statusCode()).isEqualTo(201);
        TransactionResult tx = objectMapper.readValue(txResp.body(), TransactionResult.class);

        int threadCount = 30;
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger conflict = new AtomicInteger();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(threadCount);
            for (int i = 0; i < threadCount; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    HttpResponse<String> resp = postJson(
                        "/api/transactions/" + tx.id() + "/reverse",
                        Map.of("X-Client-Id", "admin"),
                        Map.of("memo", "concurrent reverse")
                    );
                    if (resp.statusCode() == 201) {
                        succeeded.incrementAndGet();
                    } else {
                        assertThat(resp.statusCode()).isEqualTo(409);
                        conflict.incrementAndGet();
                    }
                    return null;
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }

        System.out.printf(
            "[CONCURRENT-REVERSAL] threads=%d hikariPoolSize=%d succeeded201=%d conflict409=%d%n",
            threadCount, hikariPoolSize(), succeeded.get(), conflict.get()
        );

        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(conflict.get()).isEqualTo(threadCount - 1);
        assertThat(getBalanceHttp(alice.id()).balanceMinor()).isEqualTo(1_000L);
        assertThat(getBalanceHttp(bob.id()).balanceMinor()).isZero();
    }

    @Test
    void opposingTransfersBetweenTwoAccountsProduceZeroDeadlocks() throws Exception {
        AccountResult acctA = createAccountHttp("deadlock-a", AccountType.CUSTOMER_WALLET, "USD");
        AccountResult acctB = createAccountHttp("deadlock-b", AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, acctA.id(), 100_000L, "seed A"
        ).statusCode()).isEqualTo(201);
        assertThat(postTransferHttp(
            "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, acctB.id(), 100_000L, "seed B"
        ).statusCode()).isEqualTo(201);

        int threadCount = 20;
        int iterationsPerThread = 25;
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(threadCount);
            for (int t = 0; t < threadCount; t++) {
                boolean forward = (t % 2 == 0);
                long source = forward ? acctA.id() : acctB.id();
                long dest = forward ? acctB.id() : acctA.id();
                String client = forward ? "deadlock-a" : "deadlock-b";
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < iterationsPerThread; i++) {
                        HttpResponse<String> resp = postTransferHttp(
                            client, uniqueKey(), source, dest, 10L, "opposing"
                        );
                        if (resp.statusCode() == 201) {
                            succeeded.incrementAndGet();
                        } else {
                            failed.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        }

        int total = threadCount * iterationsPerThread;
        System.out.printf(
            "[OPPOSING-TRANSFERS] threads=%d requests=%d hikariPoolSize=%d succeeded201=%d failed=%d%n",
            threadCount, total, hikariPoolSize(), succeeded.get(), failed.get()
        );

        assertThat(failed.get()).isZero();
        assertThat(succeeded.get()).isEqualTo(total);
        assertThat(getBalanceHttp(acctA.id()).balanceMinor()).isEqualTo(100_000L);
        assertThat(getBalanceHttp(acctB.id()).balanceMinor()).isEqualTo(100_000L);
    }

    @Test
    void randomConcurrentTransfersIncludingDepositsPreserveAllInvariants() throws Exception {
        int walletCount = 6;
        List<AccountResult> wallets = new ArrayList<>(walletCount);
        for (int i = 0; i < walletCount; i++) {
            AccountResult w = createAccountHttp("rand-client-" + i, AccountType.CUSTOMER_WALLET, "USD");
            wallets.add(w);
            assertThat(postTransferHttp(
                "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, w.id(), 5_000L, "seed"
            ).statusCode()).isEqualTo(201);
        }

        int threadCount = 24;
        int opsPerThread = 15;
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger posted = new AtomicInteger();
        AtomicInteger rejectedInsufficient = new AtomicInteger();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(threadCount);
            for (int t = 0; t < threadCount; t++) {
                long seed = 20261227L + t;
                futures.add(executor.submit(() -> {
                    Random rng = new Random(seed);
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < opsPerThread; i++) {
                        boolean deposit = rng.nextInt(4) == 0;
                        long source = deposit
                            ? LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID
                            : wallets.get(rng.nextInt(walletCount)).id();
                        int destIdx = rng.nextInt(walletCount);
                        long dest = wallets.get(destIdx).id();
                        if (source == dest) {
                            dest = wallets.get((destIdx + 1) % walletCount).id();
                        }
                        long amount = 100L + rng.nextInt(2_000);
                        String client = deposit ? "admin" : "rand-client";
                        HttpResponse<String> resp = postTransferHttp(
                            client, uniqueKey(), source, dest, amount, "random"
                        );
                        if (resp.statusCode() == 201) {
                            posted.incrementAndGet();
                        } else {
                            assertThat(resp.statusCode()).isEqualTo(422);
                            rejectedInsufficient.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        }

        System.out.printf(
            "[RANDOM-CONCURRENT] threads=%d requests=%d hikariPoolSize=%d posted201=%d insufficient422=%d%n",
            threadCount, threadCount * opsPerThread, hikariPoolSize(), posted.get(), rejectedInsufficient.get()
        );

        assertThat(posted.get() + rejectedInsufficient.get()).isEqualTo(threadCount * opsPerThread);

        // Invariant 1: total debits == total credits across all journal entries
        BigDecimal totalDebits = jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(amount_minor), 0) FROM journal_entries WHERE direction = 'DEBIT'",
            BigDecimal.class
        );
        BigDecimal totalCredits = jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(amount_minor), 0) FROM journal_entries WHERE direction = 'CREDIT'",
            BigDecimal.class
        );
        assertThat(totalDebits).isEqualByComparingTo(totalCredits);

        // Invariant 2: sum of all recomputed balances across all accounts == 0
        List<Map<String, Object>> accountRows = jdbcTemplate.queryForList(
            """
            SELECT a.id,
                   a.is_system,
                   a.allow_negative,
                   COALESCE(SUM(CASE WHEN je.direction = 'CREDIT' THEN je.amount_minor
                                     WHEN je.direction = 'DEBIT'  THEN -je.amount_minor
                                     ELSE 0 END), 0) AS recomputed_balance,
                   ab.balance_minor AS cached_balance
              FROM accounts a
              LEFT JOIN journal_entries je ON je.account_id = a.id
              LEFT JOIN account_balances ab ON ab.account_id = a.id
             GROUP BY a.id, a.is_system, a.allow_negative, ab.balance_minor
             ORDER BY a.id
            """
        );

        BigDecimal netLedgerSum = BigDecimal.ZERO;
        for (Map<String, Object> row : accountRows) {
            long accountId = ((Number) row.get("id")).longValue();
            boolean isSystem = (Boolean) row.get("is_system");
            boolean allowNegative = (Boolean) row.get("allow_negative");
            BigDecimal recomputed = (BigDecimal) row.get("recomputed_balance");
            Number cached = (Number) row.get("cached_balance");

            netLedgerSum = netLedgerSum.add(recomputed);

            if (!allowNegative) {
                assertThat(recomputed.longValueExact())
                    .as("non-negative account %d", accountId)
                    .isGreaterThanOrEqualTo(0L);
            }
            if (isSystem) {
                assertThat(cached).isNull();
            } else {
                assertThat(cached).isNotNull();
                assertThat(cached.longValue()).isEqualTo(recomputed.longValueExact());
            }
            assertThat(getBalanceHttp(accountId).balanceMinor()).isEqualTo(recomputed.longValueExact());
        }

        assertThat(netLedgerSum).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private AccountResult createAccountHttp(String clientId, AccountType accountType, String currency) throws Exception {
        HttpResponse<String> resp = postJson(
            "/api/accounts",
            Map.of("X-Client-Id", clientId),
            Map.of("accountType", accountType.name(), "currency", currency)
        );
        assertThat(resp.statusCode()).isEqualTo(201);
        return objectMapper.readValue(resp.body(), AccountResult.class);
    }

    private AccountBalanceResult getBalanceHttp(long accountId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/accounts/" + accountId + "/balance"))
            .timeout(Duration.ofSeconds(30))
            .GET()
            .build();
        HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return objectMapper.readValue(resp.body(), AccountBalanceResult.class);
    }

    private HttpResponse<String> postTransferHttp(
        String clientId,
        String idempotencyKey,
        long sourceAccountId,
        long destinationAccountId,
        long amountMinor,
        String memo
    ) throws Exception {
        return postJson(
            "/api/transfers",
            Map.of("X-Client-Id", clientId, "Idempotency-Key", idempotencyKey),
            Map.of(
                "sourceAccountId", sourceAccountId,
                "destinationAccountId", destinationAccountId,
                "amountMinor", amountMinor,
                "memo", memo
            )
        );
    }

    private HttpResponse<String> postJson(
        String path,
        Map<String, String> headers,
        Map<String, Object> body
    ) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        return sendPostJson(path, headers, json);
    }

    private HttpResponse<String> sendPostJson(
        String path,
        Map<String, String> headers,
        String bodyJson
    ) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json");
        headers.forEach(builder::header);
        HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofString(bodyJson)).build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private int hikariPoolSize() {
        if (dataSource instanceof HikariDataSource hikari) {
            return hikari.getMaximumPoolSize();
        }
        return -1;
    }

    private long tableCount(String tableName) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + tableName, Long.class);
        return count == null ? 0L : count;
    }

    private String uniqueKey() {
        return "key-" + UUID.randomUUID();
    }
}
