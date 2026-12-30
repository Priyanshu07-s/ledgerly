package com.ledgerly.ai;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Configuration properties for the read-only Ask-the-Ledger AI assistant (PRD A1-A7).
 */
@Validated
@ConfigurationProperties(prefix = "ledgerly.ai.assistant")
public class AssistantProperties {

    @Positive
    private int maxHistoryTurns = 6;

    @Positive
    private int maxHistoryEvents = 30;

    @Positive
    private int maxToolCallsPerRequest = 8;

    @Positive
    private int maxResultSize = 20;

    @Positive
    private long timeoutMs = 30_000L;

    @Positive
    private long totalTimeoutMs = 60_000L;

    @Positive
    private long proposalTtlSeconds = 300L;

    @Min(0)
    private long evalDelayMs = 16_000L;

    public int getMaxHistoryTurns() {
        return maxHistoryTurns;
    }

    public void setMaxHistoryTurns(int maxHistoryTurns) {
        this.maxHistoryTurns = maxHistoryTurns;
    }

    public int getMaxHistoryEvents() {
        return maxHistoryEvents;
    }

    public void setMaxHistoryEvents(int maxHistoryEvents) {
        this.maxHistoryEvents = maxHistoryEvents;
    }

    public int getMaxToolCallsPerRequest() {
        return maxToolCallsPerRequest;
    }

    public void setMaxToolCallsPerRequest(int maxToolCallsPerRequest) {
        this.maxToolCallsPerRequest = maxToolCallsPerRequest;
    }

    public int getMaxResultSize() {
        return maxResultSize;
    }

    public void setMaxResultSize(int maxResultSize) {
        this.maxResultSize = maxResultSize;
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public long getTotalTimeoutMs() {
        return totalTimeoutMs;
    }

    public void setTotalTimeoutMs(long totalTimeoutMs) {
        this.totalTimeoutMs = totalTimeoutMs;
    }

    public long getProposalTtlSeconds() {
        return proposalTtlSeconds;
    }

    public void setProposalTtlSeconds(long proposalTtlSeconds) {
        this.proposalTtlSeconds = proposalTtlSeconds;
    }

    public long getEvalDelayMs() {
        return evalDelayMs;
    }

    public void setEvalDelayMs(long evalDelayMs) {
        this.evalDelayMs = evalDelayMs;
    }
}
