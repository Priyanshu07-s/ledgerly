package com.ledgerly.ai;

import com.ledgerly.security.UserRole;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * Records assistant latency, token usage, request counts, and tool-call counts in Micrometer (PRD A6).
 */
@Service
public class AssistantMetricsService {

    private final MeterRegistry meterRegistry;

    public AssistantMetricsService(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void recordRequest(
        UserRole role,
        String modelName,
        String outcome,
        long latencyMs,
        int promptTokens,
        int completionTokens,
        int totalTokens
    ) {
        String safeRole = role != null ? role.name() : "UNKNOWN";
        String safeModel = (modelName == null || modelName.isBlank()) ? "unknown" : modelName;

        Counter.builder("ledgerly.assistant.requests")
            .tag("role", safeRole)
            .tag("outcome", outcome)
            .register(meterRegistry)
            .increment();

        Timer.builder("ledgerly.assistant.latency")
            .tag("role", safeRole)
            .tag("outcome", outcome)
            .register(meterRegistry)
            .record(Math.max(0L, latencyMs), TimeUnit.MILLISECONDS);

        if (promptTokens > 0) {
            Counter.builder("ledgerly.assistant.tokens.prompt")
                .tag("role", safeRole)
                .tag("model", safeModel)
                .register(meterRegistry)
                .increment(promptTokens);
        }
        if (completionTokens > 0) {
            Counter.builder("ledgerly.assistant.tokens.completion")
                .tag("role", safeRole)
                .tag("model", safeModel)
                .register(meterRegistry)
                .increment(completionTokens);
        }
        if (totalTokens > 0) {
            Counter.builder("ledgerly.assistant.tokens.total")
                .tag("role", safeRole)
                .tag("model", safeModel)
                .register(meterRegistry)
                .increment(totalTokens);
        }
    }

    public void recordToolCall(String toolName, UserRole role, String outcome) {
        Counter.builder("ledgerly.assistant.tool.calls")
            .tag("tool", toolName)
            .tag("role", role != null ? role.name() : "UNKNOWN")
            .tag("outcome", outcome)
            .register(meterRegistry)
            .increment();
    }
}
