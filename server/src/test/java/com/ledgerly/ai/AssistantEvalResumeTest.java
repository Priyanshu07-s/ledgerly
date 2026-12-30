package com.ledgerly.ai;

import com.ledgerly.ai.AssistantEvalTest.EvalProgress;
import com.ledgerly.ai.AssistantEvalTest.EvalQuestionResult;
import com.ledgerly.ai.AssistantEvalTest.ScriptedQuestion;
import com.ledgerly.ledger.LedgerReadService;
import com.ledgerly.risk.RiskQueryService;
import com.ledgerly.security.AuthenticatedClient;
import com.ledgerly.security.RateLimitFilter;
import com.ledgerly.security.SecurityLimitsProperties;
import com.ledgerly.security.UserRole;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for assistant eval dataset/resume logic and chat rate limiting (no network calls).
 */
class AssistantEvalResumeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void scriptedEvaluationDatasetHasTwentyQuestionsAndResumesCleanlyAfterRateLimit() throws Exception {
        List<ScriptedQuestion> questions = AssistantEvalTest.loadQuestions(objectMapper);
        assertThat(questions).hasSize(20);
        assertThat(questions)
            .extracting(ScriptedQuestion::expectedTool)
            .contains("getBalance", "searchTransactions", "getRiskAssessment", "listFlagged", "NONE");

        Path tempProgress = Path.of("target", "assistant-eval", "resume-unit-test.json");
        Files.deleteIfExists(tempProgress);

        EvalProgress partial = AssistantEvalTest.loadProgress(objectMapper, tempProgress)
            .withAliceSessionId("alice-sess-1");
        partial.results().put("AE-01", new EvalQuestionResult("AE-01", true, 1, 200L, 50, "ok"));
        partial.results().put("AE-02", new EvalQuestionResult("AE-02", true, 1, 180L, 45, "denied"));
        AssistantEvalTest.saveProgress(objectMapper, tempProgress, partial);

        EvalProgress reloaded = AssistantEvalTest.loadProgress(objectMapper, tempProgress);
        assertThat(reloaded.aliceSessionId()).isEqualTo("alice-sess-1");
        List<ScriptedQuestion> remaining = AssistantEvalTest.pendingQuestions(questions, reloaded);
        assertThat(remaining).hasSize(18);
        assertThat(remaining.getFirst().id()).isEqualTo("AE-03");
        assertThat(AssistantEvalTest.isRateLimitError("HTTP 429 rate_limit_exceeded")).isTrue();

        Files.deleteIfExists(tempProgress);
    }

    @Test
    void chatEndpointRateLimitEnforcesConfiguredRequestsPerMinuteAndResetsNextWindow() throws Exception {
        SecurityLimitsProperties props = new SecurityLimitsProperties();
        props.getRateLimit().setChatPerMinute(2);

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-30T10:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        RateLimitFilter filter = new RateLimitFilter(props, objectMapper, clock);
        FilterChain passChain = (req, res) -> {};

        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/assistant/chat");
            req.setRemoteAddr("10.0.0.15");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, passChain);
            assertThat(res.getStatus()).isEqualTo(200);
        }

        // 3rd request within the same minute -> 429 RATE_LIMITED
        MockHttpServletRequest third = new MockHttpServletRequest("POST", "/api/assistant/chat");
        third.setRemoteAddr("10.0.0.15");
        MockHttpServletResponse thirdRes = new MockHttpServletResponse();
        filter.doFilter(third, thirdRes, passChain);
        assertThat(thirdRes.getStatus()).isEqualTo(429);
        assertThat(thirdRes.getContentAsString()).contains("RATE_LIMITED");

        // Advance to next minute window -> allowed again
        now.set(Instant.parse("2026-12-30T10:01:05Z"));
        MockHttpServletRequest nextWindow = new MockHttpServletRequest("POST", "/api/assistant/chat");
        nextWindow.setRemoteAddr("10.0.0.15");
        MockHttpServletResponse nextRes = new MockHttpServletResponse();
        filter.doFilter(nextWindow, nextRes, passChain);
        assertThat(nextRes.getStatus()).isEqualTo(200);
    }

    @Test
    void toolArgumentsRejectInvalidIdsTimestampsStatusesAndLimits() {
        LedgerReadService ledgerReadService = mock(LedgerReadService.class);
        RiskQueryService riskQueryService = mock(RiskQueryService.class);
        AssistantMetricsService metrics = new AssistantMetricsService(new SimpleMeterRegistry());
        AssistantProperties props = new AssistantProperties();

        LedgerAssistantTools tools = new LedgerAssistantTools(
            new AuthenticatedClient("admin", "admin", UserRole.ADMIN),
            ledgerReadService,
            riskQueryService,
            props,
            metrics,
            new AtomicInteger()
        );

        assertThatThrownBy(() -> tools.getBalance(0))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive");
        assertThatThrownBy(() -> tools.getRiskAssessment(-4))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive");
        assertThatThrownBy(() -> tools.searchTransactions(null, "INVALID_STATUS", null, null, null, 5))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Invalid transaction status");
        assertThatThrownBy(() -> tools.searchTransactions(null, null, "not-a-timestamp", null, null, 5))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Invalid ISO-8601 timestamp");
        assertThatThrownBy(() -> tools.listFlagged("BOGUS", 5))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Invalid review status");
    }

    @Test
    void toolFailuresReturnFixedSafeMessagesToModelAndNeverLeakSqlOrRawExceptions() {
        LedgerReadService ledgerReadService = mock(LedgerReadService.class);
        RiskQueryService riskQueryService = mock(RiskQueryService.class);
        when(ledgerReadService.getAccountBalanceScoped(anyLong(), anyString(), anyBoolean()))
            .thenThrow(new InvalidDataAccessResourceUsageException(
                "PreparedStatementCallback; bad SQL grammar [SELECT * FROM users WHERE password_hash = ?]"
            ));

        AssistantMetricsService metrics = new AssistantMetricsService(new SimpleMeterRegistry());
        LedgerAssistantTools tools = new LedgerAssistantTools(
            new AuthenticatedClient("admin", "admin", UserRole.ADMIN),
            ledgerReadService,
            riskQueryService,
            new AssistantProperties(),
            metrics,
            new AtomicInteger()
        );

        DefaultToolCallingManager manager = DefaultToolCallingManager.builder()
            .toolExecutionExceptionProcessor(
                DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build()
            )
            .build();

        Prompt prompt = new Prompt(
            "check balance",
            ToolCallingChatOptions.builder().toolCallbacks(ToolCallbacks.from(tools)).build()
        );
        ChatResponse response = new ChatResponse(
            List.of(new Generation(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("tc-sql", "function", "getBalance", "{\"accountId\":1}")))
                .build())),
            ChatResponseMetadata.builder().build()
        );

        ToolExecutionResult execResult = manager.executeToolCalls(prompt, response);
        ToolResponseMessage trm = (ToolResponseMessage) execResult.conversationHistory().getLast();
        String responseToModel = trm.getResponses().getFirst().responseData();
        assertThat(responseToModel)
            .isEqualTo("Tool execution failed.")
            .doesNotContain("SELECT * FROM")
            .doesNotContain("password_hash")
            .doesNotContain("PreparedStatementCallback");
    }
}
