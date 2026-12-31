package com.ledgerly;

import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountStatus;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.CreateAccountCommand;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.LedgerService;
import com.ledgerly.ledger.PageResponse;
import com.ledgerly.ledger.ReconciliationReport;
import com.ledgerly.ledger.ReverseTransactionCommand;
import com.ledgerly.ledger.TransactionDetailResult;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.ledger.TransactionStatus;
import com.ledgerly.ledger.TransferCommand;
import com.ledgerly.risk.RiskScoringService;
import com.ledgerly.security.UserRepository;
import com.ledgerly.security.UserRole;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestSecurityCredentials;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for PRD Section 8 dashboard endpoints:
 * paginated accounts list, filtered/paginated transactions list, transaction entry details,
 * and latest reconciliation status.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
    "ledgerly.pagination.default-page-size=2",
    "ledgerly.pagination.max-page-size=4"
})
class DashboardEndpointsIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private RiskScoringService riskScoringService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    void accountsTransactionsDetailsReconciliationAndPaginationEnforceRolesFiltersAndOwnership() throws Exception {
        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String analystToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "analyst", TestSecurityCredentials.ANALYST_PASSWORD
        );
        String aliceToken = TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            "dash-alice", "dash-alice", UserRole.CLIENT, "alice-pass-123"
        );
        String bobToken = TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            "dash-bob", "dash-bob", UserRole.CLIENT, "bob-pass-123"
        );
        String carolToken = TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            "dash-carol", "dash-carol", UserRole.CLIENT, "carol-pass-123"
        );

        // Latest reconciliation is 404 before any run (ADMIN & ANALYST), 403 for CLIENT, 401 unauthenticated
        assertThat(get(null, "/api/reconciliation/latest").statusCode()).isEqualTo(401);
        assertThat(get(aliceToken, "/api/reconciliation/latest").statusCode()).isEqualTo(403);
        assertThat(get(adminToken, "/api/reconciliation/latest").statusCode()).isEqualTo(404);
        assertThat(get(analystToken, "/api/reconciliation/latest").statusCode()).isEqualTo(404);

        // Create multiple accounts for pagination & filter tests (6 non-system + 1 system = 7 total)
        AccountResult aliceWallet1 = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "dash-alice", "dash-alice", "d-a1")
        );
        AccountResult aliceWallet2 = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.LIABILITY, "USD", "dash-alice", "dash-alice", "d-a2")
        );
        AccountResult aliceWallet3 = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "dash-alice", "dash-alice", "d-a3")
        );
        AccountResult aliceWallet4 = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "dash-alice", "dash-alice", "d-a4")
        );
        AccountResult aliceWallet5 = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "dash-alice", "dash-alice", "d-a5")
        );
        AccountResult bobWallet = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "dash-bob", "dash-bob", "d-b1")
        );
        AccountResult carolWallet = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "dash-carol", "dash-carol", "d-c1")
        );
        ledgerService.freezeAccount(aliceWallet5.id(), "admin", "d-frz");

        // Fund and execute transfers across Alice, Bob, Carol + reverse one
        ledgerService.transfer(new TransferCommand(
            "admin", "d-f-a", LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, aliceWallet1.id(), 500_000L, "fund alice", "df-a"
        ));
        ledgerService.transfer(new TransferCommand(
            "admin", "d-f-b", LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, bobWallet.id(), 200_000L, "fund bob", "df-b"
        ));

        TransactionResult aliceToBob = ledgerService.transfer(new TransferCommand(
            "dash-alice", "d-t1", aliceWallet1.id(), bobWallet.id(), 10_000L, "100% Invoice Payment", "dt-1"
        ));
        TransactionResult aliceInternal = ledgerService.transfer(new TransferCommand(
            "dash-alice", "d-t2", aliceWallet1.id(), aliceWallet2.id(), 20_000L, "Savings move", "dt-2"
        ));
        TransactionResult bobToCarol = ledgerService.transfer(new TransferCommand(
            "dash-bob", "d-t3", bobWallet.id(), carolWallet.id(), 50_000L, "Carol payout", "dt-3"
        ));
        TransactionResult bobToCarolReversedOrig = ledgerService.transfer(new TransferCommand(
            "dash-bob", "d-t4", bobWallet.id(), carolWallet.id(), 25_000L, "Duplicate wire", "dt-4"
        ));
        TransactionResult bobReversal = ledgerService.reverseTransaction(
            new ReverseTransactionCommand(bobToCarolReversedOrig.id(), "admin", "Manual reverse", "dt-rev")
        );

        // Risk-score HIGH tx on Alice to prove CLIENT never sees risk details on /api/transactions or /api/transactions/{id}
        TransactionResult aliceHighTx = ledgerService.transfer(new TransferCommand(
            "dash-alice", "d-t5", aliceWallet1.id(), aliceWallet3.id(), 100_000L, "Nightly wire", "dt-5"
        ));
        jdbcTemplate.update(
            "UPDATE transactions SET created_at = ? WHERE id = ?",
            Timestamp.from(Instant.parse("2026-12-28T02:00:00Z")),
            aliceHighTx.id()
        );
        riskScoringService.assessAndRecord(aliceHighTx.id());

        // Set explicit timestamps on bobToCarol and aliceInternal for time-window filter tests
        jdbcTemplate.update(
            "UPDATE transactions SET created_at = ? WHERE id = ?",
            Timestamp.from(Instant.parse("2026-12-25T10:00:00Z")),
            aliceToBob.id()
        );
        jdbcTemplate.update(
            "UPDATE transactions SET created_at = ? WHERE id = ?",
            Timestamp.from(Instant.parse("2026-12-26T10:00:00Z")),
            aliceInternal.id()
        );

        // ---- 1. GET /api/accounts: Auth, Ownership, Filters, Pagination ----
        assertThat(get(null, "/api/accounts").statusCode()).isEqualTo(401);

        // Default page size = 2 for ADMIN sees all accounts (system + 7 non-system = 8)
        HttpResponse<String> adminAccPage0Resp = get(adminToken, "/api/accounts");
        assertThat(adminAccPage0Resp.statusCode()).isEqualTo(200);
        PageResponse<AccountResult> adminAccPage0 = objectMapper.readValue(
            adminAccPage0Resp.body(), new TypeReference<>() {}
        );
        assertThat(adminAccPage0.page()).isZero();
        assertThat(adminAccPage0.size()).isEqualTo(2);
        assertThat(adminAccPage0.totalElements()).isEqualTo(8);
        assertThat(adminAccPage0.totalPages()).isEqualTo(4);
        assertThat(adminAccPage0.hasNext()).isTrue();
        assertThat(adminAccPage0.items()).hasSize(2);
        assertThat(adminAccPage0.items().getFirst().id()).isEqualTo(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
        assertThat(adminAccPage0.items().getFirst().balanceMinor()).isEqualTo(-700_000L);

        // ANALYST requesting oversized ?size=200 is clamped to maxPageSize=4
        HttpResponse<String> analystClampedAcc = get(analystToken, "/api/accounts?page=0&size=200");
        assertThat(analystClampedAcc.statusCode()).isEqualTo(200);
        PageResponse<AccountResult> analystAccPage = objectMapper.readValue(
            analystClampedAcc.body(), new TypeReference<>() {}
        );
        assertThat(analystAccPage.size()).isEqualTo(4);
        assertThat(analystAccPage.items()).hasSize(4);
        assertThat(analystAccPage.hasNext()).isTrue();

        // Filters on /api/accounts (status, accountType, ownerClientId)
        HttpResponse<String> frozenFilter = get(analystToken, "/api/accounts?status=FROZEN&ownerClientId=dash-alice");
        assertThat(frozenFilter.statusCode()).isEqualTo(200);
        PageResponse<AccountResult> frozenPage = objectMapper.readValue(frozenFilter.body(), new TypeReference<>() {});
        assertThat(frozenPage.items()).extracting(AccountResult::id).containsExactly(aliceWallet5.id());

        HttpResponse<String> liabilityFilter = get(adminToken, "/api/accounts?accountType=LIABILITY&ownerClientId=dash-alice");
        assertThat(liabilityFilter.statusCode()).isEqualTo(200);
        PageResponse<AccountResult> liabilityPage = objectMapper.readValue(liabilityFilter.body(), new TypeReference<>() {});
        assertThat(liabilityPage.items()).extracting(AccountResult::id).containsExactly(aliceWallet2.id());

        // CLIENT sees ONLY its own 5 accounts (never system account or Bob/Carol accounts) and size=999 clamps to 4
        HttpResponse<String> aliceAccResp = get(aliceToken, "/api/accounts?page=0&size=999");
        assertThat(aliceAccResp.statusCode()).isEqualTo(200);
        PageResponse<AccountResult> aliceAccPage0 = objectMapper.readValue(aliceAccResp.body(), new TypeReference<>() {});
        assertThat(aliceAccPage0.size()).isEqualTo(4);
        assertThat(aliceAccPage0.totalElements()).isEqualTo(5);
        assertThat(aliceAccPage0.totalPages()).isEqualTo(2);
        assertThat(aliceAccPage0.items()).allSatisfy(acc -> {
            assertThat(acc.ownerClientId()).isEqualTo("dash-alice");
            assertThat(acc.system()).isFalse();
        });

        HttpResponse<String> aliceAccPage1 = get(aliceToken, "/api/accounts?page=1&size=999");
        PageResponse<AccountResult> alicePage1Parsed = objectMapper.readValue(aliceAccPage1.body(), new TypeReference<>() {});
        assertThat(alicePage1Parsed.items()).hasSize(1);
        assertThat(alicePage1Parsed.hasNext()).isFalse();

        // CLIENT filtering by another client's ownerClientId -> 403
        assertThat(get(aliceToken, "/api/accounts?ownerClientId=dash-bob").statusCode()).isEqualTo(403);
        // Invalid page / size -> 400
        assertThat(get(adminToken, "/api/accounts?page=-1").statusCode()).isEqualTo(400);
        assertThat(get(adminToken, "/api/accounts?size=0").statusCode()).isEqualTo(400);

        // ---- 2. GET /api/transactions: Roles, Filters, Max Page Size, Isolation ----
        assertThat(get(null, "/api/transactions").statusCode()).isEqualTo(401);

        // ANALYST sees all transactions (8 total), clamped size=99 -> 4 per page
        HttpResponse<String> analystTxResp = get(analystToken, "/api/transactions?page=0&size=99");
        assertThat(analystTxResp.statusCode()).isEqualTo(200);
        PageResponse<Map<String, Object>> analystTxPage = objectMapper.readValue(
            analystTxResp.body(), new TypeReference<>() {}
        );
        assertThat(analystTxPage.size()).isEqualTo(4);
        assertThat(analystTxPage.totalElements()).isEqualTo(8);
        assertThat(analystTxPage.totalPages()).isEqualTo(2);
        assertThat(analystTxPage.items()).hasSize(4);

        // Status filter: REVERSAL
        HttpResponse<String> revFilter = get(adminToken, "/api/transactions?status=REVERSAL");
        assertThat(revFilter.statusCode()).isEqualTo(200);
        PageResponse<Map<String, Object>> revPage = objectMapper.readValue(revFilter.body(), new TypeReference<>() {});
        assertThat(revPage.items()).hasSize(1);
        assertThat(((Number) revPage.items().getFirst().get("transactionId")).longValue()).isEqualTo(bobReversal.id());

        // memoContains filter with SQL LIKE metacharacter '%' escaped cleanly
        HttpResponse<String> memoFilter = get(analystToken, "/api/transactions?memoContains=100%25%20invoice");
        assertThat(memoFilter.statusCode()).isEqualTo(200);
        PageResponse<Map<String, Object>> memoPage = objectMapper.readValue(memoFilter.body(), new TypeReference<>() {});
        assertThat(memoPage.items()).hasSize(1);
        assertThat(((Number) memoPage.items().getFirst().get("transactionId")).longValue()).isEqualTo(aliceToBob.id());

        // Date window filter (from..to)
        HttpResponse<String> dateFilter = get(
            adminToken,
            "/api/transactions?from=2026-12-25T00:00:00Z&to=2026-12-26T23:59:59Z"
        );
        assertThat(dateFilter.statusCode()).isEqualTo(200);
        PageResponse<Map<String, Object>> datePage = objectMapper.readValue(dateFilter.body(), new TypeReference<>() {});
        assertThat(datePage.items()).hasSize(2);

        // Invalid range & pagination params -> 400
        assertThat(get(adminToken, "/api/transactions?from=2026-12-28T00:00:00Z&to=2026-12-27T00:00:00Z").statusCode())
            .isEqualTo(400);
        assertThat(get(adminToken, "/api/transactions?page=-1").statusCode()).isEqualTo(400);
        assertThat(get(adminToken, "/api/transactions?size=0").statusCode()).isEqualTo(400);

        // CLIENT (Carol) sees ONLY her 3 Bob->Carol transactions (and NO Alice/funding transactions, NO risk details)
        HttpResponse<String> carolTxResp = get(carolToken, "/api/transactions?size=10");
        assertThat(carolTxResp.statusCode()).isEqualTo(200);
        PageResponse<Map<String, Object>> carolTxPage = objectMapper.readValue(
            carolTxResp.body(), new TypeReference<>() {}
        );
        assertThat(carolTxPage.size()).isEqualTo(4);
        assertThat(carolTxPage.totalElements()).isEqualTo(3);
        assertThat(carolTxPage.items())
            .extracting(item -> ((Number) item.get("transactionId")).longValue())
            .containsExactlyInAnyOrder(bobToCarol.id(), bobToCarolReversedOrig.id(), bobReversal.id());

        // CLIENT (Alice) sees NO risk score/reasons/signals even for her HIGH-risk tx, and cannot filter by Bob's/system account
        HttpResponse<String> aliceTxResp = get(aliceToken, "/api/transactions?size=10");
        assertThat(aliceTxResp.statusCode()).isEqualTo(200);
        assertThat(aliceTxResp.body())
            .doesNotContain("riskLevel")
            .doesNotContain("signals")
            .doesNotContain("explanation");
        PageResponse<Map<String, Object>> aliceTxPage = objectMapper.readValue(
            aliceTxResp.body(), new TypeReference<>() {}
        );
        assertThat(aliceTxPage.items())
            .extracting(item -> ((Number) item.get("transactionId")).longValue())
            .doesNotContain(bobToCarol.id(), bobToCarolReversedOrig.id(), bobReversal.id());

        assertThat(get(aliceToken, "/api/transactions?accountId=" + bobWallet.id()).statusCode()).isEqualTo(403);
        assertThat(get(aliceToken, "/api/transactions?accountId=1").statusCode()).isEqualTo(403);

        // ---- 3. GET /api/transactions/{id}: Entry Details, Ownership, No Risk Details ----
        assertThat(get(null, "/api/transactions/" + aliceToBob.id()).statusCode()).isEqualTo(401);
        assertThat(get(adminToken, "/api/transactions/999999").statusCode()).isEqualTo(404);

        // Carol is NOT in aliceToBob or aliceHighTx -> 403
        assertThat(get(carolToken, "/api/transactions/" + aliceToBob.id()).statusCode()).isEqualTo(403);
        assertThat(get(carolToken, "/api/transactions/" + aliceHighTx.id()).statusCode()).isEqualTo(403);

        // Alice CAN view aliceToBob AND aliceHighTx entry details, with ZERO risk fields
        HttpResponse<String> aliceDetailResp = get(aliceToken, "/api/transactions/" + aliceHighTx.id());
        assertThat(aliceDetailResp.statusCode()).isEqualTo(200);
        assertThat(aliceDetailResp.body())
            .doesNotContain("riskLevel")
            .doesNotContain("signals")
            .doesNotContain("explanation");
        TransactionDetailResult aliceDetail = objectMapper.readValue(aliceDetailResp.body(), TransactionDetailResult.class);
        assertThat(aliceDetail.transactionId()).isEqualTo(aliceHighTx.id());
        assertThat(aliceDetail.amountMinor()).isEqualTo(100_000L);
        assertThat(aliceDetail.currency()).isEqualTo("USD");
        assertThat(aliceDetail.entries()).hasSize(2);
        assertThat(aliceDetail.entries())
            .extracting(e -> e.direction().name() + ":" + e.accountId() + ":" + e.amountMinor())
            .containsExactlyInAnyOrder(
                "DEBIT:" + aliceWallet1.id() + ":100000",
                "CREDIT:" + aliceWallet3.id() + ":100000"
            );

        // ANALYST can inspect any transaction detail including entries (Bob->Carol reversal)
        HttpResponse<String> analystDetailResp = get(analystToken, "/api/transactions/" + bobReversal.id());
        assertThat(analystDetailResp.statusCode()).isEqualTo(200);
        TransactionDetailResult revDetail = objectMapper.readValue(analystDetailResp.body(), TransactionDetailResult.class);
        assertThat(revDetail.status()).isEqualTo(TransactionStatus.REVERSAL);
        assertThat(revDetail.reversesId()).isEqualTo(bobToCarolReversedOrig.id());
        assertThat(revDetail.entries()).hasSize(2);

        // ---- 4. POST /api/reconciliation & GET /api/reconciliation/latest ----
        assertThat(post(analystToken, "/api/reconciliation").statusCode()).isEqualTo(403);
        assertThat(post(aliceToken, "/api/reconciliation").statusCode()).isEqualTo(403);

        HttpResponse<String> runResp = post(adminToken, "/api/reconciliation");
        assertThat(runResp.statusCode()).isEqualTo(200);
        ReconciliationReport ranReport = objectMapper.readValue(runResp.body(), ReconciliationReport.class);
        assertThat(ranReport.clean()).isTrue();

        // Both ADMIN and ANALYST can fetch latest reconciliation result; CLIENT still gets 403
        HttpResponse<String> adminLatestResp = get(adminToken, "/api/reconciliation/latest");
        assertThat(adminLatestResp.statusCode()).isEqualTo(200);
        ReconciliationReport adminLatest = objectMapper.readValue(adminLatestResp.body(), ReconciliationReport.class);
        assertThat(adminLatest.clean()).isEqualTo(ranReport.clean());
        assertThat(adminLatest.accountsChecked()).isEqualTo(ranReport.accountsChecked());
        assertThat(adminLatest.transactionsChecked()).isEqualTo(ranReport.transactionsChecked());
        assertThat(adminLatest.systemFundingBalanceMinor()).isEqualTo(ranReport.systemFundingBalanceMinor());
        assertThat(adminLatest.ranAt()).isEqualTo(ranReport.ranAt());

        HttpResponse<String> analystLatestResp = get(analystToken, "/api/reconciliation/latest");
        assertThat(analystLatestResp.statusCode()).isEqualTo(200);
        ReconciliationReport analystLatest = objectMapper.readValue(analystLatestResp.body(), ReconciliationReport.class);
        assertThat(analystLatest.ranAt()).isEqualTo(ranReport.ranAt());

        assertThat(get(aliceToken, "/api/reconciliation/latest").statusCode()).isEqualTo(403);
        assertThat(get(null, "/api/reconciliation/latest").statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(15))
            .GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(15))
            .POST(HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
