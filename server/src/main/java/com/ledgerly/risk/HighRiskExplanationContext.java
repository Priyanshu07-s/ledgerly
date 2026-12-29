package com.ledgerly.risk;

import java.util.List;
import java.util.Map;

/**
 * Minimal risk-assessment snapshot exposed by {@code com.ledgerly.risk} services to {@code com.ledgerly.ai}
 * for generating a grounded explanation without coupling AI to ledger persistence.
 */
public record HighRiskExplanationContext(
    long assessmentId,
    long transactionId,
    int score,
    RiskLevel riskLevel,
    Map<String, Object> signals,
    List<String> deterministicReasons,
    String currency,
    long amountMinor,
    String memo,
    int attemptCount,
    int velocityWindowMinutes,
    int velocityMinCount,
    double zScoreThreshold,
    long roundDivisorMinor,
    int unusualHourStart,
    int unusualHourEnd
) {
}
