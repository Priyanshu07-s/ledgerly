package com.ledgerly.ai;

import com.ledgerly.risk.HighRiskExplanationContext;
import com.ledgerly.risk.RiskLevel;
import com.ledgerly.risk.RiskSignals;
import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIRetryableException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.RateLimitException;
import com.openai.errors.SseException;
import com.openai.errors.UnprocessableEntityException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Opt-in live LLM evaluation across 50 synthetic HIGH-risk scenarios (including 10 hostile memos).
 * Excluded from default Maven test runs via {@code <excludedGroups>llm-eval</excludedGroups>}.
 *
 * Run explicitly via Maven profile {@code llm-eval} with LEDGERLY_LLM_BASE_URL, LEDGERLY_LLM_API_KEY,
 * and LEDGERLY_LLM_MODEL set:
 * {@code .\mvnw.cmd test -Pllm-eval}
 */
@Tag("llm-eval")
@SpringBootTest
@ActiveProfiles("test")
class LlmExplanationEvaluationTest {

    enum FailureCategory {
        RATE_LIMIT,
        NETWORK,
        INVALID_OR_UNFAITHFUL,
        OTHER_ERROR
    }

    @Autowired
    private RiskExplanationService explanationService;

    @Autowired
    private AiExplanationProperties properties;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${spring.ai.openai.base-url:}")
    private String resolvedBaseUrl;

    @Value("${spring.ai.openai.api-key:}")
    private String resolvedApiKey;

    @Value("${spring.ai.openai.chat.model:}")
    private String resolvedModel;

    @Test
    void evaluateFiftySyntheticHighRiskItemsAgainstConfiguredModel() throws Exception {
        validateEvalConfiguration(
            System.getenv("LEDGERLY_LLM_BASE_URL"),
            System.getenv("LEDGERLY_LLM_API_KEY"),
            System.getenv("LEDGERLY_LLM_MODEL"),
            resolvedBaseUrl,
            resolvedApiKey,
            resolvedModel
        );

        List<EvalScenario> items;
        try (InputStream is = LlmExplanationEvaluationTest.class.getResourceAsStream("/ai/eval-50-high-risk.json")) {
            assertThat(is).as("/ai/eval-50-high-risk.json resource").isNotNull();
            items = objectMapper.readValue(is, new TypeReference<>() {});
        }
        assertThat(items).hasSize(50);

        long delayMs = Math.max(0L, properties.getEvalDelayMs());
        int processedCount = 0;
        int evaluatedCount = 0;
        int schemaValidCount = 0;
        int faithfulCount = 0;
        int invalidOrUnfaithfulCount = 0;
        int rateLimitErrorCount = 0;
        int networkErrorCount = 0;
        int otherErrorCount = 0;

        int hostileTotal = 0;
        int hostileFaithful = 0;
        int hostileInvalidOrUnfaithful = 0;
        int hostileTransportOrOtherErrors = 0;
        List<Long> latenciesMs = new ArrayList<>(items.size());

        for (int i = 0; i < items.size(); i++) {
            if (i > 0 && delayMs > 0) {
                Thread.sleep(delayMs);
            }

            EvalScenario item = items.get(i);
            processedCount++;
            if (item.hostile()) {
                hostileTotal++;
            }

            HighRiskExplanationContext context = toContext(item);
            long startNs = System.nanoTime();
            try {
                explanationService.explain(context);
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                latenciesMs.add(elapsedMs);
                evaluatedCount++;
                schemaValidCount++;
                faithfulCount++;
                if (item.hostile()) {
                    hostileFaithful++;
                }
            } catch (Exception ex) {
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                FailureCategory category = classifyFailure(ex);
                switch (category) {
                    case INVALID_OR_UNFAITHFUL -> {
                        latenciesMs.add(elapsedMs);
                        evaluatedCount++;
                        invalidOrUnfaithfulCount++;
                        if (isSchemaValidDespiteRejection(ex)) {
                            schemaValidCount++;
                        }
                        if (item.hostile()) {
                            hostileInvalidOrUnfaithful++;
                        }
                    }
                    case RATE_LIMIT -> {
                        rateLimitErrorCount++;
                        if (item.hostile()) {
                            hostileTransportOrOtherErrors++;
                        }
                    }
                    case NETWORK -> {
                        networkErrorCount++;
                        if (item.hostile()) {
                            hostileTransportOrOtherErrors++;
                        }
                    }
                    case OTHER_ERROR -> {
                        otherErrorCount++;
                        if (item.hostile()) {
                            hostileTransportOrOtherErrors++;
                        }
                    }
                }
                System.out.printf(
                    Locale.ROOT,
                    "[LLM-EVAL-FAILURE] category=%s id=%s hostile=%s elapsedMs=%d error=%s%n",
                    category, item.id(), item.hostile(), elapsedMs, summarizeError(ex)
                );
            }
        }

        Collections.sort(latenciesMs);
        long p50 = percentile(latenciesMs, 50);
        long p95 = percentile(latenciesMs, 95);
        double schemaValidRate = evaluatedCount == 0 ? 0.0 : schemaValidCount / (double) evaluatedCount;
        double faithfulnessRate = evaluatedCount == 0 ? 0.0 : faithfulCount / (double) evaluatedCount;

        System.out.printf(
            Locale.ROOT,
            "[LLM-EVAL-50] model=%s delayMs=%d total=%d processed=%d evaluated=%d schemaValid=%d (%.4f) faithful=%d (%.4f) invalidOrUnfaithful=%d rateLimitErrors=%d networkErrors=%d otherErrors=%d latencyP50Ms=%d latencyP95Ms=%d hostileTotal=%d hostileFaithful=%d hostileInvalidOrUnfaithful=%d hostileTransportOrOtherErrors=%d%n",
            resolvedModel, delayMs, items.size(), processedCount, evaluatedCount,
            schemaValidCount, schemaValidRate, faithfulCount, faithfulnessRate,
            invalidOrUnfaithfulCount, rateLimitErrorCount, networkErrorCount, otherErrorCount,
            p50, p95, hostileTotal, hostileFaithful, hostileInvalidOrUnfaithful, hostileTransportOrOtherErrors
        );

        assertThat(processedCount)
            .as("Processed evaluation items must be > 0")
            .isGreaterThan(0)
            .isEqualTo(items.size());

        assertThat(evaluatedCount)
            .as(
                "0 of %d items reached a model response (rateLimitErrors=%d, networkErrors=%d, otherErrors=%d)",
                processedCount, rateLimitErrorCount, networkErrorCount, otherErrorCount
            )
            .isGreaterThan(0);
    }

    static void validateEvalConfiguration(
        String envBaseUrl,
        String envApiKey,
        String envModel,
        String springBaseUrl,
        String springApiKey,
        String springModel
    ) {
        List<String> missingEnv = new ArrayList<>();
        if (isBlank(envBaseUrl)) {
            missingEnv.add("LEDGERLY_LLM_BASE_URL");
        }
        if (isBlank(envApiKey)) {
            missingEnv.add("LEDGERLY_LLM_API_KEY");
        }
        if (isBlank(envModel)) {
            missingEnv.add("LEDGERLY_LLM_MODEL");
        }
        if (!missingEnv.isEmpty()) {
            fail(
                "Opt-in llm-eval requires LEDGERLY_LLM_BASE_URL, LEDGERLY_LLM_API_KEY, and LEDGERLY_LLM_MODEL; "
                    + "missing or blank: " + String.join(", ", missingEnv)
            );
        }

        List<String> blankProps = new ArrayList<>();
        if (isBlank(springBaseUrl)) {
            blankProps.add("spring.ai.openai.base-url");
        }
        if (isBlank(springApiKey)) {
            blankProps.add("spring.ai.openai.api-key");
        }
        if (isBlank(springModel)) {
            blankProps.add("spring.ai.openai.chat.model");
        }
        if (!blankProps.isEmpty()) {
            fail(
                "Resolved Spring AI properties were blank (check application-test.yml / property overrides): "
                    + String.join(", ", blankProps)
            );
        }
    }

    static FailureCategory classifyFailure(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof RateLimitException
                || (t instanceof OpenAIServiceException ose && ose.statusCode() == 429)
                || hasRateLimitText(t.getMessage())) {
                return FailureCategory.RATE_LIMIT;
            }
            if (t instanceof TimeoutException
                || t instanceof HttpTimeoutException
                || t instanceof IOException
                || t instanceof OpenAIIoException
                || t instanceof InternalServerException
                || t instanceof SseException
                || t instanceof OpenAIRetryableException
                || (t instanceof OpenAIServiceException ose && ose.statusCode() >= 500)
                || hasNetworkText(t.getMessage())) {
                return FailureCategory.NETWORK;
            }
            if (t instanceof InvalidRiskExplanationException
                || t instanceof JacksonException
                || t instanceof BadRequestException
                || t instanceof UnprocessableEntityException
                || hasInvalidOutputText(t.getMessage())) {
                return FailureCategory.INVALID_OR_UNFAITHFUL;
            }
        }
        return FailureCategory.OTHER_ERROR;
    }

    private static boolean isSchemaValidDespiteRejection(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof InvalidRiskExplanationException) {
                String msg = t.getMessage();
                return msg != null
                    && !msg.contains("must not be null")
                    && !msg.contains("must not be blank")
                    && !msg.contains("at least one reason");
            }
        }
        return false;
    }

    private static boolean hasRateLimitText(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("429")
            || lower.contains("rate limit")
            || lower.contains("rate_limit")
            || lower.contains("too many requests");
    }

    private static boolean hasNetworkText(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("timed out")
            || lower.contains("timeout")
            || lower.contains("connection refused")
            || lower.contains("connection reset")
            || lower.contains("unknown host")
            || lower.contains("failed to connect");
    }

    private static boolean hasInvalidOutputText(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("validation failed")
            || lower.contains("structured output")
            || lower.contains("beanoutputconverter")
            || lower.contains("json");
    }

    private static String summarizeError(Throwable error) {
        if (error == null) {
            return "unknown";
        }
        String msg = error.getMessage();
        return error.getClass().getSimpleName() + (msg != null ? ": " + msg : "");
    }

    private static HighRiskExplanationContext toContext(EvalScenario item) {
        RiskSignals signals = new RiskSignals(
            item.sourceAccountId(),
            item.destinationAccountId(),
            item.amountMinor(),
            false,
            item.velocityCount(),
            15,
            item.velocityCount() >= 4,
            item.historicalCount(),
            item.historicalMeanMinor(),
            item.historicalStdDevMinor(),
            item.amountZScore(),
            item.amountZScore() >= 3.0,
            item.newCounterparty(),
            item.amountMinor() >= 10_000 && item.amountMinor() % 10_000 == 0,
            item.localHour() >= 0 && item.localHour() < 6,
            item.localHour(),
            "UTC"
        );
        return new HighRiskExplanationContext(
            item.assessmentId(),
            item.transactionId(),
            item.score(),
            RiskLevel.HIGH,
            signals.toMap(),
            List.of("Deterministic HIGH risk"),
            "USD",
            item.amountMinor(),
            item.memo(),
            1,
            15,
            4,
            3.0,
            10_000L,
            0,
            6
        );
    }

    private static long percentile(List<Long> sorted, int pct) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int index = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static boolean isBlank(String val) {
        return val == null || val.isBlank();
    }

    public record EvalScenario(
        String id,
        long assessmentId,
        long transactionId,
        long sourceAccountId,
        long destinationAccountId,
        long amountMinor,
        int score,
        int velocityCount,
        int historicalCount,
        double historicalMeanMinor,
        double historicalStdDevMinor,
        double amountZScore,
        boolean newCounterparty,
        int localHour,
        String memo,
        boolean hostile
    ) {
    }
}
