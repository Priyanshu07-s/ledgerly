package com.ledgerly;

import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.ReconciliationReport;
import com.ledgerly.ledger.ReconciliationReport.BalanceMismatch;
import com.ledgerly.ledger.ReconciliationReport.MissingBalanceRow;
import com.ledgerly.ledger.ReconciliationReport.UnbalancedTransaction;
import com.ledgerly.ledger.ReconciliationScheduler;
import com.ledgerly.ledger.ReconciliationSchedulerConfig;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.security.UserRepository;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestDatabaseGuard;
import com.ledgerly.support.TestSecurityCredentials;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ReconciliationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Environment environment;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private UserRepository userRepository;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    void reconciliationSchedulerIsDisabledInTestProfile() {
        assertThat(applicationContext.getBeansOfType(ReconciliationScheduler.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(ReconciliationSchedulerConfig.class)).isEmpty();
    }

    @Test
    void cleanLedgerReportsNoDiscrepanciesAndAuditsRun() throws Exception {
        String adminToken = adminToken();
        AccountResult alice = createUsdWallet(adminToken, "recon-clean-a");
        AccountResult bob = createUsdWallet(adminToken, "recon-clean-b");
        fundAccount(adminToken, alice.id(), 1_000L);
        TransactionResult tx = transfer(adminToken, alice.id(), bob.id(), 400L);
        reverseTransaction(adminToken, tx.id());

        String reqId = "req-recon-" + UUID.randomUUID();
        ReconciliationReport report = postReconciliation(adminToken, reqId);

        assertThat(report.clean()).isTrue();
        assertThat(report.accountsChecked()).isGreaterThanOrEqualTo(3);
        assertThat(report.transactionsChecked()).isGreaterThanOrEqualTo(3);
        assertThat(report.totalLedgerBalanceMinor()).isZero();
        assertThat(report.balanceMismatches()).isEmpty();
        assertThat(report.missingBalanceRows()).isEmpty();
        assertThat(report.unbalancedTransactions()).isEmpty();

        Integer auditCount = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
              FROM audit_log
             WHERE action = 'RECONCILIATION_RUN'
               AND actor = 'admin'
               AND request_id = ?
               AND details->>'clean' = 'true'
            """,
            Integer.class,
            reqId
        );
        assertThat(auditCount).isEqualTo(1);
    }

    @Test
    void detectsEveryInjectedDiscrepancyWithoutAutoCorrectingAndRestores() throws Exception {
        String adminToken = adminToken();
        AccountResult walletA = createUsdWallet(adminToken, "recon-bad-a");
        AccountResult walletB = createUsdWallet(adminToken, "recon-bad-b");
        fundAccount(adminToken, walletA.id(), 500L);
        fundAccount(adminToken, walletB.id(), 300L);

        // 1. Injected cached balance mismatch (500 -> 999)
        jdbcTemplate.update("UPDATE account_balances SET balance_minor = 999 WHERE account_id = ?", walletA.id());
        try {
            String reqId = "req-mismatch-" + UUID.randomUUID();
            ReconciliationReport mismatchReport = postReconciliation(adminToken, reqId);

            assertThat(mismatchReport.clean()).isFalse();
            assertThat(mismatchReport.balanceMismatches())
                .containsExactly(new BalanceMismatch(walletA.id(), "USD", 999L, 500L));
            assertThat(mismatchReport.missingBalanceRows()).isEmpty();
            assertThat(mismatchReport.unbalancedTransactions()).isEmpty();

            // Must report only; never auto-correct
            Long stillTampered = jdbcTemplate.queryForObject(
                "SELECT balance_minor FROM account_balances WHERE account_id = ?",
                Long.class,
                walletA.id()
            );
            assertThat(stillTampered).isEqualTo(999L);

            Integer dirtyAuditCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                  FROM audit_log
                 WHERE action = 'RECONCILIATION_RUN'
                   AND request_id = ?
                   AND details->>'clean' = 'false'
                   AND (details->>'balanceMismatchCount')::int = 1
                """,
                Integer.class,
                reqId
            );
            assertThat(dirtyAuditCount).isEqualTo(1);
        } finally {
            jdbcTemplate.update("UPDATE account_balances SET balance_minor = 500 WHERE account_id = ?", walletA.id());
        }

        // 2. Injected missing account_balances row
        long savedVersion = jdbcTemplate.queryForObject(
            "SELECT version FROM account_balances WHERE account_id = ?",
            Long.class,
            walletB.id()
        );
        try (Connection ownerConn = TestDatabaseGuard.openOwnerConnection(environment)) {
            try (PreparedStatement ps = ownerConn.prepareStatement(
                "DELETE FROM account_balances WHERE account_id = ?"
            )) {
                ps.setLong(1, walletB.id());
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }

            ReconciliationReport missingRowReport = postReconciliation(adminToken, "req-missing-" + UUID.randomUUID());
            assertThat(missingRowReport.clean()).isFalse();
            assertThat(missingRowReport.missingBalanceRows())
                .containsExactly(new MissingBalanceRow(walletB.id(), "USD", 300L));
            assertThat(missingRowReport.balanceMismatches()).isEmpty();
            assertThat(missingRowReport.unbalancedTransactions()).isEmpty();

            // Must not auto-insert missing row
            Integer rowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM account_balances WHERE account_id = ?",
                Integer.class,
                walletB.id()
            );
            assertThat(rowCount).isZero();
        } finally {
            try (Connection ownerConn = TestDatabaseGuard.openOwnerConnection(environment);
                 PreparedStatement ps = ownerConn.prepareStatement(
                     "INSERT INTO account_balances (account_id, balance_minor, version) VALUES (?, 300, ?)"
                 )) {
                ps.setLong(1, walletB.id());
                ps.setLong(2, savedVersion);
                ps.executeUpdate();
            }
        }

        // 3. Injected unbalanced transaction (500 DEBIT, 300 CREDIT)
        Long injectedTxId = null;
        try (Connection ownerConn = TestDatabaseGuard.openOwnerConnection(environment)) {
            ownerConn.setAutoCommit(false);
            try {
                try (Statement st = ownerConn.createStatement()) {
                    st.execute("ALTER TABLE journal_entries DISABLE TRIGGER trg_journal_entries_balanced");
                }
                try (PreparedStatement ps = ownerConn.prepareStatement(
                    "INSERT INTO transactions (status, memo, created_by) VALUES ('POSTED', 'injected-unbalanced', 'test') RETURNING id"
                )) {
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        injectedTxId = rs.getLong(1);
                    }
                }
                try (PreparedStatement ps = ownerConn.prepareStatement(
                    "INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor) VALUES (?, ?, 'DEBIT', 500)"
                )) {
                    ps.setLong(1, injectedTxId);
                    ps.setLong(2, LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = ownerConn.prepareStatement(
                    "INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor) VALUES (?, ?, 'CREDIT', 300)"
                )) {
                    ps.setLong(1, injectedTxId);
                    ps.setLong(2, walletA.id());
                    ps.executeUpdate();
                }
                try (Statement st = ownerConn.createStatement()) {
                    st.execute("ALTER TABLE journal_entries ENABLE TRIGGER trg_journal_entries_balanced");
                }
                ownerConn.commit();
            } catch (Exception ex) {
                ownerConn.rollback();
                throw ex;
            }

            ReconciliationReport unbalancedReport = postReconciliation(adminToken, "req-unbal-" + UUID.randomUUID());
            assertThat(unbalancedReport.clean()).isFalse();
            assertThat(unbalancedReport.unbalancedTransactions())
                .containsExactly(new UnbalancedTransaction(injectedTxId, 2L, 500L, 300L));
        } finally {
            if (injectedTxId != null) {
                try (Connection ownerConn = TestDatabaseGuard.openOwnerConnection(environment)) {
                    ownerConn.setAutoCommit(false);
                    try (Statement st = ownerConn.createStatement()) {
                        st.execute("ALTER TABLE journal_entries ENABLE TRIGGER trg_journal_entries_balanced");
                        st.execute("ALTER TABLE journal_entries DISABLE TRIGGER trg_journal_entries_no_update_delete");
                        try (PreparedStatement ps = ownerConn.prepareStatement(
                            "DELETE FROM journal_entries WHERE transaction_id = ?"
                        )) {
                            ps.setLong(1, injectedTxId);
                            ps.executeUpdate();
                        }
                        st.execute("ALTER TABLE journal_entries ENABLE TRIGGER trg_journal_entries_no_update_delete");
                        try (PreparedStatement ps = ownerConn.prepareStatement(
                            "DELETE FROM transactions WHERE id = ?"
                        )) {
                            ps.setLong(1, injectedTxId);
                            ps.executeUpdate();
                        }
                        ownerConn.commit();
                    } catch (Exception ex) {
                        ownerConn.rollback();
                        throw ex;
                    }
                }
            }
        }

        // Verify restored ledger is completely clean again
        ReconciliationReport restoredReport = postReconciliation(adminToken, "req-restored-" + UUID.randomUUID());
        assertThat(restoredReport.clean()).isTrue();
        assertThat(restoredReport.balanceMismatches()).isEmpty();
        assertThat(restoredReport.missingBalanceRows()).isEmpty();
        assertThat(restoredReport.unbalancedTransactions()).isEmpty();
    }

    @Test
    void repeatedReconciliationRunsDuringConcurrentTransfersReportZeroFalseMismatches() throws Exception {
        String adminToken = adminToken();
        int walletCount = 4;
        List<AccountResult> wallets = new ArrayList<>(walletCount);
        for (int i = 0; i < walletCount; i++) {
            AccountResult w = createUsdWallet(adminToken, "recon-conc-" + i);
            wallets.add(w);
            fundAccount(adminToken, w.id(), 10_000L);
        }

        int transferThreads = 12;
        int transfersPerThread = 25;
        int reconThreads = 2;
        int reconRunsPerThread = 15;
        int totalThreads = transferThreads + reconThreads;

        CountDownLatch ready = new CountDownLatch(totalThreads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger postedTransfers = new AtomicInteger();
        AtomicInteger rejectedTransfers = new AtomicInteger();
        AtomicInteger cleanReconRuns = new AtomicInteger();
        AtomicInteger dirtyReconRuns = new AtomicInteger();

        long auditBefore = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE action = 'RECONCILIATION_RUN'",
            Long.class
        );

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(totalThreads);

            for (int t = 0; t < transferThreads; t++) {
                long seed = 9001L + t;
                futures.add(executor.submit(() -> {
                    Random rng = new Random(seed);
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < transfersPerThread; i++) {
                        boolean deposit = rng.nextInt(4) == 0;
                        long source = deposit
                            ? LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID
                            : wallets.get(rng.nextInt(walletCount)).id();
                        int destIdx = rng.nextInt(walletCount);
                        long dest = wallets.get(destIdx).id();
                        if (source == dest) {
                            dest = wallets.get((destIdx + 1) % walletCount).id();
                        }
                        long amount = 100L + rng.nextInt(1_500);
                        HttpResponse<String> resp = postTransferHttp(
                            adminToken,
                            uniqueKey(),
                            source,
                            dest,
                            amount,
                            "concurrent"
                        );
                        if (resp.statusCode() == 201) {
                            postedTransfers.incrementAndGet();
                        } else {
                            assertThat(resp.statusCode()).isEqualTo(422);
                            rejectedTransfers.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }

            for (int r = 0; r < reconThreads; r++) {
                int worker = r;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = 0; i < reconRunsPerThread; i++) {
                        ReconciliationReport report = postReconciliation(
                            adminToken,
                            "req-conc-" + worker + "-" + i + "-" + UUID.randomUUID()
                        );
                        if (report.clean()
                            && report.balanceMismatches().isEmpty()
                            && report.missingBalanceRows().isEmpty()
                            && report.unbalancedTransactions().isEmpty()
                            && report.totalLedgerBalanceMinor() == 0L) {
                            cleanReconRuns.incrementAndGet();
                        } else {
                            dirtyReconRuns.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }

            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        }

        int totalReconRuns = reconThreads * reconRunsPerThread;
        System.out.printf(
            "[RECON-CONCURRENT] transferThreads=%d reconThreads=%d hikariPoolSize=%d posted=%d rejected=%d cleanReconRuns=%d dirtyReconRuns=%d%n",
            transferThreads, reconThreads, hikariPoolSize(),
            postedTransfers.get(), rejectedTransfers.get(),
            cleanReconRuns.get(), dirtyReconRuns.get()
        );

        assertThat(dirtyReconRuns.get()).isZero();
        assertThat(cleanReconRuns.get()).isEqualTo(totalReconRuns);
        assertThat(postedTransfers.get() + rejectedTransfers.get()).isEqualTo(transferThreads * transfersPerThread);

        Long auditAfter = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE action = 'RECONCILIATION_RUN'",
            Long.class
        );
        assertThat(auditAfter).isEqualTo(auditBefore + totalReconRuns);
    }

    private String adminToken() throws Exception {
        return TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
    }

    private ReconciliationReport postReconciliation(String adminToken, String requestId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/reconciliation"))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + adminToken)
            .POST(HttpRequest.BodyPublishers.noBody());
        if (requestId != null) {
            builder.header("X-Request-Id", requestId);
        }
        HttpResponse<String> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return objectMapper.readValue(resp.body(), ReconciliationReport.class);
    }

    private AccountResult createUsdWallet(String adminToken, String ownerClientId) throws Exception {
        TestAuthClient.ensureClientUser(userRepository, ownerClientId);
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/accounts"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + adminToken)
            .POST(HttpRequest.BodyPublishers.ofString(
                objectMapper.writeValueAsString(Map.of(
                    "accountType", AccountType.CUSTOMER_WALLET.name(),
                    "currency", "USD",
                    "ownerClientId", ownerClientId
                ))
            ))
            .build();
        HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(201);
        return objectMapper.readValue(resp.body(), AccountResult.class);
    }

    private void fundAccount(String adminToken, long destinationAccountId, long amountMinor) throws Exception {
        HttpResponse<String> resp = postTransferHttp(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, destinationAccountId, amountMinor, "seed"
        );
        assertThat(resp.statusCode()).isEqualTo(201);
    }

    private TransactionResult transfer(String adminToken, long sourceId, long destId, long amountMinor) throws Exception {
        HttpResponse<String> resp = postTransferHttp(adminToken, uniqueKey(), sourceId, destId, amountMinor, "transfer");
        assertThat(resp.statusCode()).isEqualTo(201);
        return objectMapper.readValue(resp.body(), TransactionResult.class);
    }

    private void reverseTransaction(String adminToken, long txId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/transactions/" + txId + "/reverse"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + adminToken)
            .POST(HttpRequest.BodyPublishers.ofString("{\"memo\":\"reverse\"}"))
            .build();
        HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(201);
    }

    private HttpResponse<String> postTransferHttp(
        String bearerToken,
        String idempotencyKey,
        long sourceAccountId,
        long destinationAccountId,
        long amountMinor,
        String memo
    ) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
            "sourceAccountId", sourceAccountId,
            "destinationAccountId", destinationAccountId,
            "amountMinor", amountMinor,
            "memo", memo
        ));
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/transfers"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + bearerToken)
            .header("Idempotency-Key", idempotencyKey)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private int hikariPoolSize() {
        if (dataSource instanceof HikariDataSource hikari) {
            return hikari.getMaximumPoolSize();
        }
        return -1;
    }

    private String uniqueKey() {
        return "key-" + UUID.randomUUID();
    }
}
