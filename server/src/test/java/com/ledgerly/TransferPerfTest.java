package com.ledgerly;

import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.LedgerService;
import com.ledgerly.ledger.ReconciliationReport;
import com.ledgerly.ledger.ReconciliationService;
import com.ledgerly.ledger.TransferCommand;
import com.ledgerly.security.UserRepository;
import com.ledgerly.security.UserRole;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestSecurityCredentials;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in HTTP transfer throughput & latency benchmark against {@code ledgerly_test}.
 * Excluded from default {@code .\mvnw.cmd test}; run via {@code .\mvnw.cmd test -Pperf}.
 */
@Tag("perf")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class TransferPerfTest {

    private static final int WALLET_PAIRS = 50;
    private static final long INITIAL_FUNDING_MINOR = 10_000_000L;
    private static final long TRANSFER_AMOUNT_MINOR = 100L;
    private static final int WARMUP_REQUESTS = Integer.getInteger("perf.warmup", 50);
    private static final int REQUESTS_C1 = Integer.getInteger("perf.requests.c1", 200);
    private static final int REQUESTS_C10 = Integer.getInteger("perf.requests.c10", 300);
    private static final int REQUESTS_C50 = Integer.getInteger("perf.requests.c50", 500);

    @LocalServerPort
    private int port;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private ReconciliationService reconciliationService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    void measureHttpTransferLatencyAtConcurrency1_10_50AndVerifyBalances() throws Exception {
        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String clientToken = TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            "perf-client", "perf-client", UserRole.CLIENT, "perf-pass-123"
        );

        long[] srcIds = new long[WALLET_PAIRS];
        long[] dstIds = new long[WALLET_PAIRS];
        long[] srcTransferCounts = new long[WALLET_PAIRS];
        long[] dstTransferCounts = new long[WALLET_PAIRS];

        for (int i = 0; i < WALLET_PAIRS; i++) {
            AccountResult src = createWallet(adminToken, "perf-client");
            AccountResult dst = createWallet(adminToken, "perf-client");
            srcIds[i] = src.id();
            dstIds[i] = dst.id();
            ledgerService.transfer(new TransferCommand(
                "admin",
                "perf-seed-" + i + "-" + UUID.randomUUID(),
                LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
                src.id(),
                INITIAL_FUNDING_MINOR,
                "perf-seed",
                "perf-seed-" + i
            ));
        }

        int hikariPoolSize = ((HikariDataSource) dataSource).getMaximumPoolSize();
        System.out.printf(
            Locale.ROOT,
            "[PERF-ENV] date=%s os=%s arch=%s cpus=%d java=%s hikariPoolSize=%d walletPairs=%d warmupExcluded=%d%n",
            Instant.now(),
            System.getProperty("os.name"),
            System.getProperty("os.arch"),
            Runtime.getRuntime().availableProcessors(),
            Runtime.getRuntime().version(),
            hikariPoolSize,
            WALLET_PAIRS,
            WARMUP_REQUESTS
        );

        // Excluded warm-up across all wallet pairs before measuring concurrency levels
        for (int i = 0; i < WARMUP_REQUESTS; i++) {
            int pairIdx = i % WALLET_PAIRS;
            HttpResponse<String> resp = sendTransfer(clientToken, srcIds[pairIdx], dstIds[pairIdx]);
            assertThat(resp.statusCode()).isEqualTo(201);
            srcTransferCounts[pairIdx]++;
            dstTransferCounts[pairIdx]++;
        }

        runConcurrencyLevel(1, REQUESTS_C1, clientToken, srcIds, dstIds, srcTransferCounts, dstTransferCounts);
        runConcurrencyLevel(10, REQUESTS_C10, clientToken, srcIds, dstIds, srcTransferCounts, dstTransferCounts);
        runConcurrencyLevel(50, REQUESTS_C50, clientToken, srcIds, dstIds, srcTransferCounts, dstTransferCounts);

        // Verify every perf wallet balance matches expected debits/credits exactly
        for (int i = 0; i < WALLET_PAIRS; i++) {
            long expectedSrc = INITIAL_FUNDING_MINOR - (srcTransferCounts[i] * TRANSFER_AMOUNT_MINOR);
            long expectedDst = dstTransferCounts[i] * TRANSFER_AMOUNT_MINOR;
            assertThat(ledgerService.getAccountBalance(srcIds[i]).balanceMinor())
                .as("perf source wallet %d", i)
                .isEqualTo(expectedSrc);
            assertThat(ledgerService.getAccountBalance(dstIds[i]).balanceMinor())
                .as("perf dest wallet %d", i)
                .isEqualTo(expectedDst);
        }

        // Verify full database ledger consistency via consistent-snapshot reconciliation
        ReconciliationReport recon = reconciliationService.reconcile("perf-verifier", "perf-recon");
        assertThat(recon.clean()).isTrue();
        assertThat(recon.balanceMismatches()).isEmpty();
        assertThat(recon.missingBalanceRows()).isEmpty();
        assertThat(recon.unbalancedTransactions()).isEmpty();

        assertThat(ledgerService.getAccountBalance(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID).balanceMinor())
            .isEqualTo(-(WALLET_PAIRS * INITIAL_FUNDING_MINOR));
        Long netEntries = jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_minor ELSE -amount_minor END), 0) FROM journal_entries",
            Long.class
        );
        assertThat(netEntries).isZero();
    }

    private void runConcurrencyLevel(
        int concurrency,
        int totalRequests,
        String clientToken,
        long[] srcIds,
        long[] dstIds,
        long[] srcTransferCounts,
        long[] dstTransferCounts
    ) throws Exception {
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger nextRequest = new AtomicInteger(0);
        AtomicInteger succeeded = new AtomicInteger(0);
        AtomicInteger errors = new AtomicInteger(0);
        long[] latenciesNs = new long[totalRequests];

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        List<Future<long[]>> futures = new ArrayList<>(concurrency);
        for (int workerIdx = 0; workerIdx < concurrency; workerIdx++) {
            final int pairIdx = workerIdx % WALLET_PAIRS;
            futures.add(pool.submit(() -> {
                long localOk = 0L;
                ready.countDown();
                if (!start.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start latch timed out");
                }
                while (true) {
                    int reqIndex = nextRequest.getAndIncrement();
                    if (reqIndex >= totalRequests) {
                        break;
                    }
                    long t0 = System.nanoTime();
                    try {
                        HttpResponse<String> resp = sendTransfer(clientToken, srcIds[pairIdx], dstIds[pairIdx]);
                        long elapsedNs = System.nanoTime() - t0;
                        latenciesNs[reqIndex] = elapsedNs;
                        if (resp.statusCode() == 201) {
                            succeeded.incrementAndGet();
                            localOk++;
                        } else {
                            errors.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        latenciesNs[reqIndex] = System.nanoTime() - t0;
                        errors.incrementAndGet();
                    }
                }
                return new long[] { pairIdx, localOk };
            }));
        }

        assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
        long wallStartNs = System.nanoTime();
        start.countDown();

        for (Future<long[]> f : futures) {
            long[] counts = f.get(120, TimeUnit.SECONDS);
            int pairIdx = (int) counts[0];
            srcTransferCounts[pairIdx] += counts[1];
            dstTransferCounts[pairIdx] += counts[1];
        }
        long wallNs = Math.max(1L, System.nanoTime() - wallStartNs);
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        Arrays.sort(latenciesNs);
        double p50Ms = percentileNs(latenciesNs, 50.0) / 1_000_000.0;
        double p95Ms = percentileNs(latenciesNs, 95.0) / 1_000_000.0;
        double p99Ms = percentileNs(latenciesNs, 99.0) / 1_000_000.0;
        double wallMs = wallNs / 1_000_000.0;
        double throughput = succeeded.get() / (wallNs / 1_000_000_000.0);

        System.out.printf(
            Locale.ROOT,
            "[PERF-RESULT] concurrency=%d requests=%d succeeded=%d errors=%d wallTimeMs=%.2f throughputReqPerSec=%.2f p50Ms=%.2f p95Ms=%.2f p99Ms=%.2f%n",
            concurrency,
            totalRequests,
            succeeded.get(),
            errors.get(),
            wallMs,
            throughput,
            p50Ms,
            p95Ms,
            p99Ms
        );

        assertThat(errors.get()).as("errors at concurrency=%d", concurrency).isZero();
        assertThat(succeeded.get()).isEqualTo(totalRequests);
    }

    private AccountResult createWallet(String adminToken, String ownerClientId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/accounts"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + adminToken)
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of(
                "accountType", AccountType.CUSTOMER_WALLET.name(),
                "currency", "USD",
                "ownerClientId", ownerClientId
            ))))
            .build();
        HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(201);
        return objectMapper.readValue(resp.body(), AccountResult.class);
    }

    private HttpResponse<String> sendTransfer(String bearerToken, long sourceAccountId, long destinationAccountId) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
            "sourceAccountId", sourceAccountId,
            "destinationAccountId", destinationAccountId,
            "amountMinor", TRANSFER_AMOUNT_MINOR,
            "memo", "perf"
        ));
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/transfers"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + bearerToken)
            .header("Idempotency-Key", "perf-" + UUID.randomUUID())
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static long percentileNs(long[] sortedNs, double pct) {
        if (sortedNs.length == 0) {
            return 0L;
        }
        int idx = (int) Math.ceil((pct / 100.0) * sortedNs.length) - 1;
        return sortedNs[Math.max(0, Math.min(idx, sortedNs.length - 1))];
    }
}
