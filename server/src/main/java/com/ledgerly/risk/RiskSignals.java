package com.ledgerly.risk;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Deterministic R2 signals computed solely from committed ledger state and configured parameters.
 */
public record RiskSignals(
    long sourceAccountId,
    long destinationAccountId,
    long amountMinor,
    boolean systemFunding,
    int velocityCount,
    int velocityWindowMinutes,
    boolean velocityTriggered,
    int historicalCount,
    double historicalMeanMinor,
    double historicalStdDevMinor,
    double amountZScore,
    boolean zScoreTriggered,
    boolean newCounterparty,
    boolean roundNumber,
    boolean unusualHour,
    int localHour,
    String timeZone
) {
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("sourceAccountId", sourceAccountId);
        map.put("destinationAccountId", destinationAccountId);
        map.put("amountMinor", amountMinor);
        map.put("systemFunding", systemFunding);
        map.put("velocityCount", velocityCount);
        map.put("velocityWindowMinutes", velocityWindowMinutes);
        map.put("velocityTriggered", velocityTriggered);
        map.put("historicalCount", historicalCount);
        map.put("historicalMeanMinor", historicalMeanMinor);
        map.put("historicalStdDevMinor", historicalStdDevMinor);
        map.put("amountZScore", amountZScore);
        map.put("zScoreTriggered", zScoreTriggered);
        map.put("newCounterparty", newCounterparty);
        map.put("roundNumber", roundNumber);
        map.put("unusualHour", unusualHour);
        map.put("localHour", localHour);
        map.put("timeZone", timeZone);
        return Map.copyOf(map);
    }
}
