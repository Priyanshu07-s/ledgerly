package com.ledgerly.ai;

import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.risk.RiskAssessmentResult;
import com.ledgerly.risk.RiskLevel;
import com.ledgerly.risk.RiskScoringService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Isolated integration test verifying short LLM timeout enforcement, limited retries,
 * UNAVAILABLE marking, and preservation of deterministic reasons (PRD R7).
 */
@SpringBootTest
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
    "spring.ai.openai.chat.model=mock-risk-model",
    "ledgerly.ai.explanation.async-enabled=false",
    "ledgerly.ai.explanation.schedule-enabled=false",
    "ledgerly.ai.explanation.timeout-ms=300",
    "ledgerly.ai.explanation.max-attempts=2",
    "ledgerly.ai.explanation.retry-delay-ms=0",
    "ledgerly.ai.explanation.max-schema-retries=1"
})
class AiExplanationTimeoutIntegrationTest {

    @MockitoBean
    private ChatModel chatModel;

    @Autowired
    private RiskScoringService riskScoringService;

    @Autowired
    private RiskExplanationWorker explanationWorker;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void stubDefaultOptions() {
        when(chatModel.getOptions()).thenReturn(ChatOptions.builder().build());
    }

    @AfterEach
    void cleanupMocks() {
        reset(chatModel);
    }

    @Test
    void timeoutMarksExplanationUnavailableAfterLimitedRetriesAndKeepsDeterministicReasons() throws Exception {
        long src = createWallet("timeout-case-src");
        long known = createWallet("timeout-case-known");
        long dest = createWallet("timeout-case-dst");

        insertTransfer(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src, 2_000_000L, Instant.parse("2026-12-20T10:00:00Z"), "fund");
        insertTransfer(src, known, 6_000L, Instant.parse("2026-12-21T12:00:00Z"), "h1");
        insertTransfer(src, known, 11_000L, Instant.parse("2026-12-22T12:00:00Z"), "h2");
        insertTransfer(src, known, 8_500L, Instant.parse("2026-12-23T12:00:00Z"), "h3");

        long highTx = insertTransfer(src, dest, 500_000L, Instant.parse("2026-12-28T02:00:00Z"), "timeout memo");
        RiskAssessmentResult result = riskScoringService.assessAndRecord(highTx);
        assertThat(result.riskLevel()).isEqualTo(RiskLevel.HIGH);
        long highAssessmentId = result.id();

        CountDownLatch releaseBlock = new CountDownLatch(1);
        when(chatModel.call(any(Prompt.class))).thenAnswer(inv -> {
            try {
                releaseBlock.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(
                List.of(new Generation(new AssistantMessage("{}"))),
                ChatResponseMetadata.builder().model("mock-risk-model").build()
            );
        });

        try {
            // Attempt 1 fails due to 300ms timeout -> stays PENDING
            assertThat(explanationWorker.processNextPendingExplanation()).isTrue();
            assertThat(loadExplanationStatus(highAssessmentId)).isEqualTo("PENDING");

            // Attempt 2 exhausts max-attempts=2 -> UNAVAILABLE, deterministic reasons kept
            assertThat(explanationWorker.processNextPendingExplanation()).isTrue();
            Map<String, Object> row = jdbcTemplate.queryForMap(
                """
                SELECT explanation_status, explanation_model, explanation_attempts, explanation_error,
                       explanation::text AS explanation_json, reasons::text AS reasons_json
                  FROM risk_assessments
                 WHERE id = ?
                """,
                highAssessmentId
            );
            assertThat(row.get("explanation_status")).isEqualTo("UNAVAILABLE");
            assertThat(row.get("explanation_model")).isEqualTo("mock-risk-model");
            assertThat(((Number) row.get("explanation_attempts")).intValue()).isEqualTo(2);
            assertThat((String) row.get("explanation_error")).contains("timed out");
            assertThat((String) row.get("explanation_json")).contains("UNAVAILABLE");
            assertThat((String) row.get("reasons_json")).contains("Round-number amount");
        } finally {
            releaseBlock.countDown();
        }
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
            "INSERT INTO transactions (status, memo, created_by, created_at) VALUES ('POSTED', ?, 'ai-test', ?) RETURNING id",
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

    private String loadExplanationStatus(long assessmentId) {
        return jdbcTemplate.queryForObject(
            "SELECT explanation_status FROM risk_assessments WHERE id = ?",
            String.class,
            assessmentId
        );
    }
}
