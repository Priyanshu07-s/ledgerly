package com.ledgerly.ai;

/**
 * Thrown when LLM explanation output fails schema validation, signal citation checks,
 * or numeric faithfulness checks.
 */
public class InvalidRiskExplanationException extends RuntimeException {

    public InvalidRiskExplanationException(String message) {
        super(message);
    }

    public InvalidRiskExplanationException(String message, Throwable cause) {
        super(message, cause);
    }
}
