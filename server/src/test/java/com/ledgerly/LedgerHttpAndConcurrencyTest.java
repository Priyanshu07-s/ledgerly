package com.ledgerly;

import com.ledgerly.ledger.AccountBalanceResult;
import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.security.UserRepository;
import com.ledgerly.security.UserRole;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestSecurityCredentials;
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
import org.springframework.security.crypto.password.PasswordEncoder;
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

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    void httpApiValidatesHeadersAndErrorBodiesNeverExposeBalances() throws Exception {
        String adminToken = adminToken();
        String aliceToken = clientToken("http-alice-user", "http-alice");
        String bobToken = clientToken("http-bob-user", "http-bob");

        AccountResult alice = createAccountHttp(aliceToken, AccountType.CUSTOMER_WALLET, "USD");
        AccountResult bob = createAccountHttp(bobToken, AccountType.CUSTOMER_WALLET, "USD");
        assertThat(alice.ownerClientId()).isEqualTo("http-alice");

        // Missing Authorization on account creation -> 401
        HttpResponse<String> unauthOnAccount = postJson(
            "/api/accounts",
            Map.of(),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD")
        );
        assertThat(unauthOnAccount.statusCode()).isEqualTo(401);

        // Fund alice with distinctive balance 777 so we can verify error bodies never leak it
        HttpResponse<String> fundResp = postTransferHttp(
            adminToken,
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
            bearerHeaders(aliceToken),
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
            Map.of("Authorization", "Bearer " + aliceToken, "Idempotency-Key", uniqueKey()),
            decimalBody
        );
        assertThat(decimalResp.statusCode()).isEqualTo(400);
        assertThat(tableCount("transactions")).isEqualTo(txBeforeDecimal);
        assertThat(getBalanceHttp(aliceToken, alice.id()).balanceMinor()).isEqualTo(777L);
        assertThat(getBalanceHttp(bobToken, bob.id()).balanceMinor()).isZero();

        // Insufficient funds -> 422 and error body must not include balance (777)
        HttpResponse<String> insufficient = postTransferHttp(
            aliceToken,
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
        HttpResponse<String> first = postTransferHttp(aliceToken, key, alice.id(), bob.id(), 100L, "m1");
        assertThat(first.statusCode()).isEqualTo(201);

        HttpResponse<String> mismatched = postTransferHttp(aliceToken, key, alice.id(), bob.id(), 101L, "m1");
        assertThat(mismatched.statusCode()).isEqualTo(422);
        assertThat(mismatched.body()).doesNotContain("677");

        // GET balance endpoint
        AccountBalanceResult aliceBal = getBalanceHttp(aliceToken, alice.id());
        assertThat(aliceBal.balanceMinor()).isEqualTo(677L);
        assertThat(getBalanceHttp(adminToken, LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID).cachedVersion()).isNull();

        // Reverse without Authorization -> 401 and leaves transaction POSTED
        TransactionResult posted = objectMapper.readValue(first.body(), TransactionResult.class);
        HttpResponse<String> unauthOnReverse = postJson(
            "/api/transactions/" + posted.id() + "/reverse",
            Map.of(),
            Map.of("memo", "unauthenticated")
        );
        assertThat(unauthOnReverse.statusCode()).isEqualTo(401);
        assertThat(getBalanceHttp(aliceToken, alice.id()).balanceMinor()).isEqualTo(677L);
        assertThat(getBalanceHttp(bobToken, bob.id()).balanceMinor()).isEqualTo(100L);

        // Reverse via HTTP -> 201, second reverse -> 409, missing tx -> 404
        HttpResponse<String> reversed = postJson(
            "/api/transactions/" + posted.id() + "/reverse",
            bearerHeaders(adminToken),
            Map.of("memo", "http reversal")
        );
        assertThat(reversed.statusCode()).isEqualTo(201);

        HttpResponse<String> secondReverse = postJson(
            "/api/transactions/" + posted.id() + "/reverse",
            bearerHeaders(adminToken),
            Map.of()
        );
        assertThat(secondReverse.statusCode()).isEqualTo(409);

        HttpResponse<String> missingTxReverse = postJson(
            "/api/transactions/999999/reverse",
            bearerHeaders(adminToken),
            Map.of()
        );
        assertThat(missingTxReverse.statusCode()).isEqualTo(404);
    }

    @Test
    void concurrentThousandRetriesCreateOneTransactionAndIdenticalResponses() throws Exception {
        String adminToken = adminToken();
        String aliceToken = clientToken("retry-alice-user", "retry-alice");
        String bobToken = clientToken("retry-bob-user", "retry-bob");

        AccountResult alice = createAccountHttp(aliceToken, AccountType.CUSTOMER_WALLET, "USD");
        AccountResult bob = createAccountHttp(bobToken, AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, alice.id(), 50_000L, "seed"
        ).statusCode()).isEqualTo(201);
        assertThat(getBalanceHttp(aliceToken, alice.id()).balanceMinor()).isEqualTo(50_000L);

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
                        Map.of("Authorization", "Bearer " + aliceToken, "Idempotency-Key", key),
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
        assertThat(getBalanceHttp(aliceToken, alice.id()).balanceMinor()).isEqualTo(49_000L);
        assertThat(getBalanceHttp(bobToken, bob.id()).balanceMinor()).isEqualTo(1_000L);
    }

    @Test
    void concurrentFiftyTransfersFromWalletHolding100SucceedsExactlyOnce() throws Exception {
        String adminToken = adminToken();
        String ownerToken = clientToken("w100-owner-user", "w100-owner");
        String destToken = clientToken("w100-dest-user", "w100-dest");

        AccountResult wallet = createAccountHttp(ownerToken, AccountType.CUSTOMER_WALLET, "USD");
        AccountResult dest = createAccountHttp(destToken, AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, wallet.id(), 100L, "seed 100"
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
                        ownerToken, uniqueKey, wallet.id(), dest.id(), 100L, "race-100"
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
        assertThat(getBalanceHttp(ownerToken, wallet.id()).balanceMinor()).isZero();
        assertThat(getBalanceHttp(destToken, dest.id()).balanceMinor()).isEqualTo(100L);
    }

    @Test
    void concurrentReversalsOfOneTransactionSucceedsExactlyOnce() throws Exception {
        String adminToken = adminToken();
        String aliceToken = clientToken("rev-alice-user", "rev-alice");
        String bobToken = clientToken("rev-bob-user", "rev-bob");

        AccountResult alice = createAccountHttp(aliceToken, AccountType.CUSTOMER_WALLET, "USD");
        AccountResult bob = createAccountHttp(bobToken, AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, alice.id(), 1_000L, "seed"
        ).statusCode()).isEqualTo(201);

        HttpResponse<String> txResp = postTransferHttp(aliceToken, uniqueKey(), alice.id(), bob.id(), 400L, "to-reverse");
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
                        bearerHeaders(adminToken),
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
        assertThat(getBalanceHttp(aliceToken, alice.id()).balanceMinor()).isEqualTo(1_000L);
        assertThat(getBalanceHttp(bobToken, bob.id()).balanceMinor()).isZero();
    }

    @Test
    void opposingTransfersBetweenTwoAccountsProduceZeroDeadlocks() throws Exception {
        String adminToken = adminToken();
        String tokenA = clientToken("deadlock-a-user", "deadlock-a");
        String tokenB = clientToken("deadlock-b-user", "deadlock-b");

        AccountResult acctA = createAccountHttp(tokenA, AccountType.CUSTOMER_WALLET, "USD");
        AccountResult acctB = createAccountHttp(tokenB, AccountType.CUSTOMER_WALLET, "USD");
        assertThat(postTransferHttp(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, acctA.id(), 100_000L, "seed A"
        ).statusCode()).isEqualTo(201);
        assertThat(postTransferHttp(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, acctB.id(), 100_000L, "seed B"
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
                String token = forward ? tokenA : tokenB;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < iterationsPerThread; i++) {
                        HttpResponse<String> resp = postTransferHttp(
                            token, uniqueKey(), source, dest, 10L, "opposing"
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
        assertThat(getBalanceHttp(tokenA, acctA.id()).balanceMinor()).isEqualTo(100_000L);
        assertThat(getBalanceHttp(tokenB, acctB.id()).balanceMinor()).isEqualTo(100_000L);
    }

    @Test
    void randomConcurrentTransfersIncludingDepositsPreserveAllInvariants() throws Exception {
        String adminToken = adminToken();
        String clientToken = clientToken("rand-client-user", "rand-client");

        int walletCount = 6;
        List<AccountResult> wallets = new ArrayList<>(walletCount);
        for (int i = 0; i < walletCount; i++) {
            AccountResult w = createAccountHttp(clientToken, AccountType.CUSTOMER_WALLET, "USD");
            wallets.add(w);
            assertThat(postTransferHttp(
                adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, w.id(), 5_000L, "seed"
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
                        String token = deposit ? adminToken : clientToken;
                        HttpResponse<String> resp = postTransferHttp(
                            token, uniqueKey(), source, dest, amount, "random"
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
            assertThat(getBalanceHttp(adminToken, accountId).balanceMinor()).isEqualTo(recomputed.longValueExact());
        }

        assertThat(netLedgerSum).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private String adminToken() throws Exception {
        return TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
    }

    private String clientToken(String username, String clientId) throws Exception {
        return TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            username, clientId, UserRole.CLIENT, "pass-" + username
        );
    }

    private Map<String, String> bearerHeaders(String token) {
        return Map.of("Authorization", "Bearer " + token);
    }

    private AccountResult createAccountHttp(String bearerToken, AccountType accountType, String currency) throws Exception {
        HttpResponse<String> resp = postJson(
            "/api/accounts",
            bearerHeaders(bearerToken),
            Map.of("accountType", accountType.name(), "currency", currency)
        );
        assertThat(resp.statusCode()).isEqualTo(201);
        return objectMapper.readValue(resp.body(), AccountResult.class);
    }

    private AccountBalanceResult getBalanceHttp(String bearerToken, long accountId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/accounts/" + accountId + "/balance"))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + bearerToken)
            .GET()
            .build();
        HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return objectMapper.readValue(resp.body(), AccountBalanceResult.class);
    }

    private HttpResponse<String> postTransferHttp(
        String bearerToken,
        String idempotencyKey,
        long sourceAccountId,
        long destinationAccountId,
        long amountMinor,
        String memo
    ) throws Exception {
        return postJson(
            "/api/transfers",
            Map.of("Authorization", "Bearer " + bearerToken, "Idempotency-Key", idempotencyKey),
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
