package com.ledgerly.ai;

/**
 * Thrown when the number of tool calls in a single assistant request exceeds the configured limit.
 */
public class AssistantToolLimitException extends RuntimeException {

    public AssistantToolLimitException(String message) {
        super(message);
    }
}
