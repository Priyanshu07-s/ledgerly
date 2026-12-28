package com.ledgerly.risk;

import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.risk.SyntheticScenarioDataset.Scenario;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestSecurityCredentials;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ReviewQueueIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RiskScoringService riskScoringService;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    void analystAndAdminManageReviewQueueClientForbiddenSingleDecisionAuditedAndNeverMovesMoney() throws Exception {
        List<Scenario> tuning = SyntheticScenarioDataset.load(objectMapper, SyntheticScenarioDataset.TUNING_RESOURCE);
        Scenario highScenario1 = tuning.get(0); // TUN-01 (SUSPICIOUS)
        Scenario highScenario2 = tuning.get(1); // TUN-02 (SUSPICIOUS)
        Scenario lowScenario = tuning.get(17);  // TUN-18 (LEGITIMATE_NORMAL)

        long highTx1 = RiskScoringAndHeldoutTest.seedScenarioTransaction(jdbcTemplate, highScenario1);
        long highTx2 = RiskScoringAndHeldoutTest.seedScenarioTransaction(jdbcTemplate, highScenario2);
        long lowTx = RiskScoringAndHeldoutTest.seedScenarioTransaction(jdbcTemplate, lowScenario);

        RiskAssessmentResult highRes1 = riskScoringService.assessAndRecord(highTx1);
        RiskAssessmentResult highRes2 = riskScoringService.assessAndRecord(highTx2);
        RiskAssessmentResult lowRes = riskScoringService.assessAndRecord(lowTx);

        assertThat(highRes1.riskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(highRes2.riskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(lowRes.riskLevel()).isEqualTo(RiskLevel.LOW);

        Long reviewId1 = findReviewIdForTx(highTx1);
        Long reviewId2 = findReviewIdForTx(highTx2);
        assertThat(reviewId1).isNotNull();
        assertThat(reviewId2).isNotNull();
        assertThat(jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM review_items WHERE transaction_id = ?", Integer.class, lowTx
        )).isZero();

        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String analystToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "analyst", TestSecurityCredentials.ANALYST_PASSWORD
        );
        String clientToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "client", TestSecurityCredentials.CLIENT_PASSWORD
        );

        // Unauthenticated gets 401
        assertThat(get("/api/reviews", null).statusCode()).isEqualTo(401);

        // CLIENT gets 403 on list, get, approve, reject, and changes nothing
        long auditBeforeClient = tableCount("audit_log");
        assertThat(get("/api/reviews", clientToken).statusCode()).isEqualTo(403);
        assertThat(get("/api/reviews/" + reviewId1, clientToken).statusCode()).isEqualTo(403);
        assertThat(postDecision("/api/reviews/" + reviewId1 + "/approve", clientToken, "client attempt", "req-c1")
            .statusCode()).isEqualTo(403);
        assertThat(postDecision("/api/reviews/" + reviewId1 + "/reject", clientToken, "client attempt", "req-c2")
            .statusCode()).isEqualTo(403);
        assertThat(tableCount("audit_log")).isEqualTo(auditBeforeClient);

        // ANALYST and ADMIN can list pending queue
        HttpResponse<String> analystList = get("/api/reviews?status=PENDING", analystToken);
        assertThat(analystList.statusCode()).isEqualTo(200);
        List<ReviewItemResult> pendingItems = objectMapper.readValue(analystList.body(), new TypeReference<>() {});
        assertThat(pendingItems).extracting(ReviewItemResult::id).contains(reviewId1, reviewId2);

        assertThat(get("/api/reviews?status=PENDING", adminToken).statusCode()).isEqualTo(200);

        // Blank reason -> 400 Bad Request
        assertThat(postDecision("/api/reviews/" + reviewId1 + "/approve", analystToken, "   ", "req-blank")
            .statusCode()).isEqualTo(400);

        // Snapshot money/ledger state before decisions
        long txCountBefore = tableCount("transactions");
        long entryCountBefore = tableCount("journal_entries");
        Long totalCachedBalanceBefore = jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(balance_minor), 0) FROM account_balances", Long.class
        );
        Long fundingBalanceBefore = jdbcTemplate.queryForObject(
            """
            SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_minor ELSE -amount_minor END), 0)
              FROM journal_entries
             WHERE account_id = ?
            """,
            Long.class,
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID
        );

        // ANALYST approves reviewId1 with a reason -> 200 & audited
        HttpResponse<String> approveResp = postDecision(
            "/api/reviews/" + reviewId1 + "/approve",
            analystToken,
            "Verified with customer callback",
            "req-app-1"
        );
        assertThat(approveResp.statusCode()).isEqualTo(200);
        ReviewItemResult approved = objectMapper.readValue(approveResp.body(), ReviewItemResult.class);
        assertThat(approved.status()).isEqualTo(ReviewStatus.APPROVED);
        assertThat(approved.decidedBy()).isEqualTo("analyst");
        assertThat(approved.decisionReason()).isEqualTo("Verified with customer callback");
        assertThat(approved.decidedAt()).isNotNull();

        // Second decision attempt (by ADMIN or ANALYST) fails with 409 and adds no audit row
        long auditAfterFirst = tableCount("audit_log");
        assertThat(postDecision(
            "/api/reviews/" + reviewId1 + "/reject",
            adminToken,
            "Late second decision",
            "req-dup-1"
        ).statusCode()).isEqualTo(409);
        assertThat(postDecision(
            "/api/reviews/" + reviewId1 + "/approve",
            adminToken,
            "Duplicate approve",
            "req-dup-2"
        ).statusCode()).isEqualTo(409);
        assertThat(tableCount("audit_log")).isEqualTo(auditAfterFirst);

        // Concurrent reject + approve race on reviewId2: strictly one succeeds (200), one gets 409
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<HttpResponse<String>> concurrentResponses = new ArrayList<>();
        try {
            List<Callable<HttpResponse<String>>> racers = List.of(
                () -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return postDecision(
                        "/api/reviews/" + reviewId2 + "/reject",
                        adminToken,
                        "Confirmed anomalous burst",
                        "req-race-reject"
                    );
                },
                () -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return postDecision(
                        "/api/reviews/" + reviewId2 + "/approve",
                        analystToken,
                        "Concurrent approve",
                        "req-race-approve"
                    );
                }
            );
            List<Future<HttpResponse<String>>> futures = racers.stream().map(pool::submit).toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<HttpResponse<String>> f : futures) {
                concurrentResponses.add(f.get(15, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(concurrentResponses)
            .extracting(HttpResponse::statusCode)
            .containsExactlyInAnyOrder(200, 409);

        // Audit rows verified for both decisions (1 each)
        assertThat(countAuditRowsForReview(reviewId1)).isEqualTo(1);
        assertThat(countAuditRowsForReview(reviewId2)).isEqualTo(1);

        Map<String, Object> audit1 = jdbcTemplate.queryForMap(
            "SELECT actor, action, request_id, details::text AS details_json FROM audit_log WHERE entity_type = 'REVIEW_ITEM' AND entity_id = ?",
            String.valueOf(reviewId1)
        );
        assertThat(audit1.get("actor")).isEqualTo("analyst");
        assertThat(audit1.get("action")).isEqualTo("REVIEW_APPROVED");
        assertThat(audit1.get("request_id")).isEqualTo("req-app-1");
        assertThat((String) audit1.get("details_json")).contains("Verified with customer callback");

        // Verify review decisions NEVER moved money or altered transactions/entries
        assertThat(tableCount("transactions")).isEqualTo(txCountBefore);
        assertThat(tableCount("journal_entries")).isEqualTo(entryCountBefore);
        Long totalCachedBalanceAfter = jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(balance_minor), 0) FROM account_balances", Long.class
        );
        Long fundingBalanceAfter = jdbcTemplate.queryForObject(
            """
            SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_minor ELSE -amount_minor END), 0)
              FROM journal_entries
             WHERE account_id = ?
            """,
            Long.class,
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID
        );
        assertThat(totalCachedBalanceAfter).isEqualTo(totalCachedBalanceBefore);
        assertThat(fundingBalanceAfter).isEqualTo(fundingBalanceBefore);
    }

    private Long findReviewIdForTx(long txId) {
        return jdbcTemplate.queryForObject(
            "SELECT id FROM review_items WHERE transaction_id = ?",
            Long.class,
            txId
        );
    }

    private int countAuditRowsForReview(long reviewId) {
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE entity_type = 'REVIEW_ITEM' AND entity_id = ?",
            Integer.class,
            String.valueOf(reviewId)
        );
        return count == null ? 0 : count;
    }

    private long tableCount(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postDecision(String path, String token, String reason, String requestId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token);
        if (requestId != null) {
            builder.header("X-Request-Id", requestId);
        }
        HttpRequest request = builder
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of("reason", reason))))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
