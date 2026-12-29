package com.ledgerly.risk;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * API representation of a flagged HIGH-risk review queue item joined with its risk assessment,
 * AI explanation state, and transaction metadata.
 */
public record ReviewItemResult(
    long id,
    long transactionId,
    long riskAssessmentId,
    ReviewStatus status,
    int score,
    RiskLevel riskLevel,
    List<String> reasons,
    Map<String, Object> signals,
    ExplanationStatus explanationStatus,
    String explanationModel,
    Map<String, Object> explanation,
    Instant explainedAt,
    long amountMinor,
    String currency,
    long sourceAccountId,
    long destinationAccountId,
    String transactionStatus,
    String decidedBy,
    String decisionReason,
    Instant decidedAt,
    Instant createdAt
) {
}
