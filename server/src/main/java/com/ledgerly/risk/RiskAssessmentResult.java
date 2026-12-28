package com.ledgerly.risk;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Persisted risk assessment result for a single ledger transaction.
 */
public record RiskAssessmentResult(
    long id,
    long transactionId,
    int score,
    RiskLevel riskLevel,
    Map<String, Object> signals,
    List<String> reasons,
    Instant assessedAt
) {
}
