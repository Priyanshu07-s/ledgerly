package com.ledgerly.ai;

/**
 * Thrown immediately when no LLM endpoint/credentials are configured so no network call is attempted.
 */
public class LlmNotConfiguredException extends RuntimeException {

    public LlmNotConfiguredException(String message) {
        super(message);
    }
}
