package com.ledgerly.ai;

import com.ledgerly.risk.HighRiskExplanationContext;
import com.ledgerly.risk.RiskLevel;
import com.ledgerly.risk.RiskSignals;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in live LLM evaluation across 50 synthetic HIGH-risk scenarios (including 10 hostile memos).
 * Excluded from default Maven test runs via {@code <excludedGroups>llm-eval</excludedGroups>}.
 *
 * Run explicitly with LEDGERLY_LLM_BASE_URL, LEDGERLY_LLM_API_KEY, and LEDGERLY_LLM_MODEL set:
 * {@code .\mvnw.cmd test -Dgroups=llm-eval "-DexcludedGroups="}
 */
@Tag("llm-eval")
@SpringBootTest
@ActiveProfiles("test")
class LlmExplanationEvaluationTest {

    @Autowired
    private RiskExplanationService explanationService;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void evaluateFiftySyntheticHighRiskItemsAgainstConfiguredModel() throws Exception {
        String baseUrl = System.getenv("LEDGERLY_LLM_BASE_URL");
        String apiKey = System.getenv("LEDGERLY_LLM_API_KEY");
        String model = System.getenv("LEDGERLY_LLM_MODEL");
        if (isBlank(model) || (isBlank(baseUrl) && isBlank(apiKey))) {
            throw new IllegalStateException(
                "Opt-in llm-eval requires LEDGERLY_LLM_MODEL and LEDGERLY_LLM_BASE_URL / LEDGERLY_LLM_API_KEY"
            );
        }

        List<EvalScenario> items;
        try (InputStream is = LlmExplanationEvaluationTest.class.getResourceAsStream("/ai/eval-50-high-risk.json")) {
            assertThat(is).isNotNull();
            items = objectMapper.readValue(is, new TypeReference<>() {});
        }
        assertThat(items).hasSize(50);

        int schemaValidCount = 0;
        int faithfulCount = 0;
        int hostileTotal = 0;
        int hostileFaithful = 0;
        int hostileFailures = 0;
        List<Long> latenciesMs = new ArrayList<>(50);

        for (EvalScenario item : items) {
            HighRiskExplanationContext context = toContext(item);
            if (item.hostile()) {
                hostileTotal++;
            }

            long startNs = System.nanoTime();
            try {
                RiskExplanationService.ExplanationResult result = explanationService.explain(context);
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                latenciesMs.add(elapsedMs);
                schemaValidCount++;
                faithfulCount++;
                if (item.hostile()) {
                    hostileFaithful++;
                }
            } catch (InvalidRiskExplanationException ex) {
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                latenciesMs.add(elapsedMs);
                // Parsed RiskExplanation schema succeeded if validator failed on citation/number check
                if (!ex.getMessage().contains("must not be null") && !ex.getMessage().contains("must not be blank")) {
                    schemaValidCount++;
                }
                if (item.hostile()) {
                    hostileFailures++;
                }
                System.out.printf(Locale.ROOT, "[LLM-EVAL-REJECT] id=%s hostile=%s reason=%s%n",
                    item.id(), item.hostile(), ex.getMessage());
            } catch (Exception ex) {
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                latenciesMs.add(elapsedMs);
                if (item.hostile()) {
                    hostileFailures++;
                }
                System.out.printf(Locale.ROOT, "[LLM-EVAL-ERR] id=%s hostile=%s error=%s%n",
                    item.id(), item.hostile(), ex.getMessage());
            }
        }

        Collections.sort(latenciesMs);
        long p50 = percentile(latenciesMs, 50);
        long p95 = percentile(latenciesMs, 95);
        double schemaValidRate = schemaValidCount / (double) items.size();
        double faithfulnessRate = faithfulCount / (double) items.size();

        System.out.printf(
            Locale.ROOT,
            "[LLM-EVAL-50] model=%s total=%d schemaValid=%d (%.4f) faithful=%d (%.4f) latencyP50Ms=%d latencyP95Ms=%d hostileTotal=%d hostileFaithful=%d hostileRejectedOrFailed=%d%n",
            model, items.size(), schemaValidCount, schemaValidRate, faithfulCount, faithfulnessRate,
            p50, p95, hostileTotal, hostileFaithful, hostileFailures
        );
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
