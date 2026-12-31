package com.ledgerly.ai;

import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.risk.ExplanationStatus;
import com.ledgerly.risk.ReviewItemResult;
import com.ledgerly.risk.ReviewQueueService;
import com.ledgerly.risk.ReviewStatus;
import com.ledgerly.risk.RiskAssessmentResult;
import com.ledgerly.risk.RiskLevel;
import com.ledgerly.risk.RiskScoringService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the full application context boots and handles HIGH-risk explanations asynchronously
 * without network calls when LEDGERLY_LLM_* environment variables are unset (PRD R7).
 */
@SpringBootTest
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
    "spring.ai.openai.base-url=",
    "spring.ai.openai.api-key=",
    "spring.ai.openai.chat.model=",
    "ledgerly.ai.explanation.async-enabled=true",
    "ledgerly.ai.explanation.schedule-enabled=false"
})
class AiUnconfiguredFallbackTest {

    @Autowired
    private RiskScoringService riskScoringService;

    @Autowired
    private ReviewQueueService reviewQueueService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void unsetLlmEnvironmentMarksHighRiskUnavailableAsynchronouslyAfterCommitWithoutNetworkCall() throws Exception {
        long src = createWallet("unconf-src");
        long known = createWallet("unconf-known");
        long dst = createWallet("unconf-dst");

        insertTransfer(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src, 2_000_000L, Instant.parse("2026-12-20T10:00:00Z"), "fund");
        insertTransfer(src, known, 6_000L, Instant.parse("2026-12-21T12:00:00Z"), "h1");
        insertTransfer(src, known, 11_000L, Instant.parse("2026-12-22T12:00:00Z"), "h2");
        insertTransfer(src, known, 8_500L, Instant.parse("2026-12-23T12:00:00Z"), "h3");

        long highTx = insertTransfer(src, dst, 500_000L, Instant.parse("2026-12-28T02:00:00Z"), "unconfigured test");
        RiskAssessmentResult result = riskScoringService.assessAndRecord(highTx);
        assertThat(result.riskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(result.reasons())
            .anyMatch(r -> r.contains("this source has never paid this destination before"))
            .anyMatch(r -> r.contains("inside the unusual window"));

        // Velocity == threshold (4 of 4 within 15-minute window) uses "reached the threshold" even when no LLM is configured
        insertTransfer(src, known, 9_100L, Instant.parse("2026-12-29T11:50:00Z"), "v1");
        insertTransfer(src, known, 9_200L, Instant.parse("2026-12-29T11:53:00Z"), "v2");
        insertTransfer(src, known, 9_300L, Instant.parse("2026-12-29T11:56:00Z"), "v3");
        long velTx = insertTransfer(src, known, 9_400L, Instant.parse("2026-12-29T11:59:00Z"), "velocity boundary");
        RiskAssessmentResult velResult = riskScoringService.assessAndRecord(velTx);
        assertThat(velResult.reasons())
            .anyMatch(r -> r.contains("4 outgoing transfers") && r.contains("reached the threshold"));

        // Wait for AsyncWakeupListener (AFTER_COMMIT) to transition status to UNAVAILABLE
        String finalStatus = waitUntilExplanationNotPending(result.id());
        assertThat(finalStatus).isEqualTo("UNAVAILABLE");

        Map<String, Object> row = jdbcTemplate.queryForMap(
            "SELECT explanation_model, explanation::text AS explanation_json, reasons::text AS reasons_json FROM risk_assessments WHERE id = ?",
            result.id()
        );
        assertThat(row.get("explanation_model")).isEqualTo("unconfigured");
        assertThat((String) row.get("explanation_json")).contains("UNAVAILABLE");
        assertThat((String) row.get("reasons_json"))
            .contains("Round-number amount")
            .contains("this source has never paid this destination before")
            .contains("inside the unusual window");

        List<ReviewItemResult> reviews = reviewQueueService.listReviews(ReviewStatus.PENDING);
        assertThat(reviews)
            .anySatisfy(item -> {
                assertThat(item.transactionId()).isEqualTo(highTx);
                assertThat(item.explanationStatus()).isEqualTo(ExplanationStatus.UNAVAILABLE);
                assertThat(item.explanationModel()).isEqualTo("unconfigured");
                assertThat(item.reasons())
                    .anyMatch(r -> r.contains("this source has never paid this destination before"))
                    .anyMatch(r -> r.contains("inside the unusual window"));
            });
    }

    private String waitUntilExplanationNotPending(long assessmentId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            String status = jdbcTemplate.queryForObject(
                "SELECT explanation_status FROM risk_assessments WHERE id = ?",
                String.class,
                assessmentId
            );
            if (status != null && !"PENDING".equals(status)) {
                return status;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for async explanation status on assessment " + assessmentId);
    }

    private long createWallet(String ownerClientId) {
        Long id = jdbcTemplate.queryForObject(
            """
            INSERT INTO accounts (account_type, currency, owner_client_id, status, is_system, allow_negative)
            VALUES ('CUSTOMER_WALLET', 'USD', ?, 'ACTIVE', FALSE, FALSE)
            RETURNING id
            """,
            Long.class,
            ownerClientId
        );
        jdbcTemplate.update("INSERT INTO account_balances (account_id, balance_minor, version) VALUES (?, 0, 0)", id);
        return id;
    }

    private long insertTransfer(long srcId, long dstId, long amountMinor, Instant createdAt, String memo) {
        Timestamp ts = Timestamp.from(createdAt);
        Long txId = jdbcTemplate.queryForObject(
            "INSERT INTO transactions (status, memo, created_by, created_at) VALUES ('POSTED', ?, 'unconf-test', ?) RETURNING id",
            Long.class,
            memo,
            ts
        );
        jdbcTemplate.update(
            "INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor, created_at) VALUES (?, ?, 'DEBIT', ?, ?), (?, ?, 'CREDIT', ?, ?)",
            txId, srcId, amountMinor, ts,
            txId, dstId, amountMinor, ts
        );
        return txId;
    }
}
