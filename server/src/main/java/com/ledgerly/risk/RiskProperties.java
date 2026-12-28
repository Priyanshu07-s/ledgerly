package com.ledgerly.risk;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.ZoneId;

/**
 * Configurable thresholds, time zone, signal weights, and outbox settings for the risk layer (PRD R1-R3).
 */
@Validated
@ConfigurationProperties(prefix = "ledgerly.risk")
public class RiskProperties {

    @NotBlank
    private String timeZone = "UTC";

    @Valid
    private Velocity velocity = new Velocity();

    @Valid
    private ZScore zScore = new ZScore();

    @Valid
    private RoundNumber roundNumber = new RoundNumber();

    @Valid
    private UnusualHour unusualHour = new UnusualHour();

    @Valid
    private Weights weights = new Weights();

    @Valid
    private Thresholds thresholds = new Thresholds();

    @Valid
    private Outbox outbox = new Outbox();

    public ZoneId resolvedZoneId() {
        return ZoneId.of(timeZone);
    }

    public String getTimeZone() {
        return timeZone;
    }

    public void setTimeZone(String timeZone) {
        ZoneId.of(timeZone);
        this.timeZone = timeZone;
    }

    public Velocity getVelocity() {
        return velocity;
    }

    public void setVelocity(Velocity velocity) {
        this.velocity = velocity;
    }

    public ZScore getZScore() {
        return zScore;
    }

    public void setZScore(ZScore zScore) {
        this.zScore = zScore;
    }

    public RoundNumber getRoundNumber() {
        return roundNumber;
    }

    public void setRoundNumber(RoundNumber roundNumber) {
        this.roundNumber = roundNumber;
    }

    public UnusualHour getUnusualHour() {
        return unusualHour;
    }

    public void setUnusualHour(UnusualHour unusualHour) {
        this.unusualHour = unusualHour;
    }

    public Weights getWeights() {
        return weights;
    }

    public void setWeights(Weights weights) {
        this.weights = weights;
    }

    public Thresholds getThresholds() {
        return thresholds;
    }

    public void setThresholds(Thresholds thresholds) {
        this.thresholds = thresholds;
    }

    public Outbox getOutbox() {
        return outbox;
    }

    public void setOutbox(Outbox outbox) {
        this.outbox = outbox;
    }

    public static class Velocity {
        @Positive
        private int windowMinutes = 15;

        @Positive
        private int minCount = 4;

        public int getWindowMinutes() {
            return windowMinutes;
        }

        public void setWindowMinutes(int windowMinutes) {
            this.windowMinutes = windowMinutes;
        }

        public int getMinCount() {
            return minCount;
        }

        public void setMinCount(int minCount) {
            this.minCount = minCount;
        }
    }

    public static class ZScore {
        @Positive
        private int minHistoryCount = 3;

        @Positive
        private double threshold = 3.0;

        @Positive
        private double minStdDevFloorMinor = 500.0;

        public int getMinHistoryCount() {
            return minHistoryCount;
        }

        public void setMinHistoryCount(int minHistoryCount) {
            this.minHistoryCount = minHistoryCount;
        }

        public double getThreshold() {
            return threshold;
        }

        public void setThreshold(double threshold) {
            this.threshold = threshold;
        }

        public double getMinStdDevFloorMinor() {
            return minStdDevFloorMinor;
        }

        public void setMinStdDevFloorMinor(double minStdDevFloorMinor) {
            this.minStdDevFloorMinor = minStdDevFloorMinor;
        }
    }

    public static class RoundNumber {
        @Positive
        private long divisorMinor = 10_000L;

        @Positive
        private long minAmountMinor = 10_000L;

        public long getDivisorMinor() {
            return divisorMinor;
        }

        public void setDivisorMinor(long divisorMinor) {
            this.divisorMinor = divisorMinor;
        }

        public long getMinAmountMinor() {
            return minAmountMinor;
        }

        public void setMinAmountMinor(long minAmountMinor) {
            this.minAmountMinor = minAmountMinor;
        }
    }

    public static class UnusualHour {
        @Min(0)
        @Max(23)
        private int startHour = 0;

        @Min(0)
        @Max(24)
        private int endHour = 6;

        public int getStartHour() {
            return startHour;
        }

        public void setStartHour(int startHour) {
            this.startHour = startHour;
        }

        public int getEndHour() {
            return endHour;
        }

        public void setEndHour(int endHour) {
            this.endHour = endHour;
        }
    }

    public static class Weights {
        @Min(0)
        private int velocity = 25;

        @Min(0)
        private int zScore = 25;

        @Min(0)
        private int newCounterparty = 20;

        @Min(0)
        private int roundNumber = 15;

        @Min(0)
        private int unusualHour = 15;

        public int getVelocity() {
            return velocity;
        }

        public void setVelocity(int velocity) {
            this.velocity = velocity;
        }

        public int getZScore() {
            return zScore;
        }

        public void setZScore(int zScore) {
            this.zScore = zScore;
        }

        public int getNewCounterparty() {
            return newCounterparty;
        }

        public void setNewCounterparty(int newCounterparty) {
            this.newCounterparty = newCounterparty;
        }

        public int getRoundNumber() {
            return roundNumber;
        }

        public void setRoundNumber(int roundNumber) {
            this.roundNumber = roundNumber;
        }

        public int getUnusualHour() {
            return unusualHour;
        }

        public void setUnusualHour(int unusualHour) {
            this.unusualHour = unusualHour;
        }
    }

    public static class Thresholds {
        @Min(0)
        @Max(100)
        private int medium = 30;

        @Min(1)
        @Max(100)
        private int high = 60;

        public int getMedium() {
            return medium;
        }

        public void setMedium(int medium) {
            this.medium = medium;
        }

        public int getHigh() {
            return high;
        }

        public void setHigh(int high) {
            this.high = high;
        }
    }

    public static class Outbox {
        private boolean scheduleEnabled = true;
        private boolean asyncEnabled = true;

        @Positive
        private long pollIntervalMs = 2000L;

        @Positive
        private int batchSize = 20;

        @Positive
        private int maxAttempts = 5;

        @Min(0)
        private long retryDelayMs = 5000L;

        @Positive
        private long leaseSeconds = 60L;

        public boolean isScheduleEnabled() {
            return scheduleEnabled;
        }

        public void setScheduleEnabled(boolean scheduleEnabled) {
            this.scheduleEnabled = scheduleEnabled;
        }

        public boolean isAsyncEnabled() {
            return asyncEnabled;
        }

        public void setAsyncEnabled(boolean asyncEnabled) {
            this.asyncEnabled = asyncEnabled;
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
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
    }
}
