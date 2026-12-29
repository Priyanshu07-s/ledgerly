package com.ledgerly.ai;

/**
 * Thrown when LLM explanation output fails schema validation, signal citation checks,
 * or numeric faithfulness checks.
 */
public class InvalidRiskExplanationException extends RuntimeException {

    private final transient RiskExplanation candidateExplanation;

    public InvalidRiskExplanationException(String message) {
        this(message, null, null);
    }

    public InvalidRiskExplanationException(String message, Throwable cause) {
        this(message, null, cause);
    }

    public InvalidRiskExplanationException(String message, RiskExplanation candidateExplanation, Throwable cause) {
        super(message, cause);
        this.candidateExplanation = candidateExplanation;
    }

    public RiskExplanation getCandidateExplanation() {
        return candidateExplanation;
    }
}
