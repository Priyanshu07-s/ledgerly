package com.ledgerly.ai;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Configuration properties for asynchronous AI risk explanations (PRD R4, R5, R7).
 */
@Validated
@ConfigurationProperties(prefix = "ledgerly.ai.explanation")
public class AiExplanationProperties {

    private boolean enabled = true;
    private boolean asyncEnabled = true;
    private boolean scheduleEnabled = true;

    @Positive
    private long pollIntervalMs = 2000L;

    @Positive
    private long timeoutMs = 15_000L;

    @Positive
    private int maxAttempts = 2;

    @Min(0)
    private long retryDelayMs = 5000L;

    @Positive
    private long leaseSeconds = 60L;

    @Min(0)
    private int maxSchemaRetries = 2;

    @Min(0)
    private long evalDelayMs = 16_000L;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isAsyncEnabled() {
        return asyncEnabled;
    }

    public void setAsyncEnabled(boolean asyncEnabled) {
        this.asyncEnabled = asyncEnabled;
    }

    public boolean isScheduleEnabled() {
        return scheduleEnabled;
    }

    public void setScheduleEnabled(boolean scheduleEnabled) {
        this.scheduleEnabled = scheduleEnabled;
    }

    public long getPollIntervalMs() {
        return pollIntervalMs;
    }

    public void setPollIntervalMs(long pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public long getRetryDelayMs() {
        return retryDelayMs;
    }

    public void setRetryDelayMs(long retryDelayMs) {
        this.retryDelayMs = retryDelayMs;
    }

    public long getLeaseSeconds() {
        return leaseSeconds;
    }

    public void setLeaseSeconds(long leaseSeconds) {
        this.leaseSeconds = leaseSeconds;
    }

    public int getMaxSchemaRetries() {
        return maxSchemaRetries;
    }

    public void setMaxSchemaRetries(int maxSchemaRetries) {
        this.maxSchemaRetries = maxSchemaRetries;
    }

    public long getEvalDelayMs() {
        return evalDelayMs;
    }

    public void setEvalDelayMs(long evalDelayMs) {
        this.evalDelayMs = evalDelayMs;
    }
}
