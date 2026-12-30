package com.ledgerly.ai;

/**
 * Schema requested from the LLM via Spring AI {@code ChatClient}.
 * The model writes only the summary and recommended action; signal reasons are authored deterministically in code.
 */
public record ModelRiskExplanation(
    String summary,
    String recommendedAction
) {
}
