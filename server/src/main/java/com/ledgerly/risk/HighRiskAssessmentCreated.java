package com.ledgerly.risk;

/**
 * Spring domain event published inside {@link RiskScoringService#assessAndRecord} when a HIGH-risk
 * assessment is inserted, allowing {@code com.ledgerly.ai} to run asynchronously after commit.
 */
public record HighRiskAssessmentCreated(
    long assessmentId,
    long transactionId
) {
}
