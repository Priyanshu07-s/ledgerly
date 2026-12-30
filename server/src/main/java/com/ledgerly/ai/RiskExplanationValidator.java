package com.ledgerly.ai;

import com.ledgerly.ai.RiskExplanation.ReasonCitation;
import com.ledgerly.ai.RiskExplanationPromptBuilder.PromptBundle;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enforces faithfulness and schema constraints on generated {@link ModelRiskExplanation} and
 * assembled {@link RiskExplanation} objects (PRD R4): any signal IDs and numbers in the summary
 * and action must match provided signal facts.
 */
@Component
public class RiskExplanationValidator {

    private static final int MAX_SUMMARY_LENGTH = 600;
    private static final int MAX_REASON_LENGTH = 400;
    private static final int MAX_ACTION_LENGTH = 200;

    private static final Pattern SIGNAL_TOKEN_PATTERN = Pattern.compile("\\bSIG_[A-Z0-9_]+\\b");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("(?<![A-Za-z0-9_])-?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?");

    public void validate(ModelRiskExplanation draft, PromptBundle promptBundle) {
        if (draft == null) {
            throw new InvalidRiskExplanationException("Explanation response must not be null");
        }
        validateSummaryAndAction(draft.summary(), draft.recommendedAction(), promptBundle);
    }

    public void validate(RiskExplanation explanation, PromptBundle promptBundle) {
        if (explanation == null) {
            throw new InvalidRiskExplanationException("Explanation response must not be null");
        }
        validateSummaryAndAction(explanation.summary(), explanation.recommendedAction(), promptBundle);

        if (explanation.reasons() == null || explanation.reasons().isEmpty()) {
            throw new InvalidRiskExplanationException("Explanation must cite at least one provided signal reason");
        }

        Set<String> allowedIds = promptBundle.allowedSignalIds();
        Set<BigDecimal> allowedNumbers = promptBundle.allowedNumbers();

        for (ReasonCitation reason : explanation.reasons()) {
            if (reason == null || reason.signalId() == null || reason.signalId().isBlank()) {
                throw new InvalidRiskExplanationException("Every reason must include a non-blank signalId");
            }
            if (!allowedIds.contains(reason.signalId())) {
                throw new InvalidRiskExplanationException(
                    "Reason cited unknown or untriggered signalId: " + reason.signalId()
                );
            }
            if (reason.explanation() == null || reason.explanation().isBlank()) {
                throw new InvalidRiskExplanationException("Reason explanation must not be blank");
            }
            if (reason.explanation().length() > MAX_REASON_LENGTH) {
                throw new InvalidRiskExplanationException("Reason explanation exceeds maximum length");
            }
            validateTextGrounding(reason.explanation(), "reason(" + reason.signalId() + ")", allowedIds, allowedNumbers);
        }
    }

    private void validateSummaryAndAction(String summary, String recommendedAction, PromptBundle promptBundle) {
        if (summary == null || summary.isBlank()) {
            throw new InvalidRiskExplanationException("Explanation summary must not be blank");
        }
        if (summary.length() > MAX_SUMMARY_LENGTH) {
            throw new InvalidRiskExplanationException("Explanation summary exceeds maximum length");
        }
        if (recommendedAction == null || recommendedAction.isBlank()) {
            throw new InvalidRiskExplanationException("Explanation recommendedAction must not be blank");
        }
        if (recommendedAction.length() > MAX_ACTION_LENGTH) {
            throw new InvalidRiskExplanationException("Explanation recommendedAction exceeds maximum length");
        }

        Set<String> allowedIds = promptBundle.allowedSignalIds();
        Set<BigDecimal> allowedNumbers = promptBundle.allowedNumbers();

        if (allowedIds.isEmpty()) {
            throw new InvalidRiskExplanationException("No triggered signal IDs available to justify HIGH-risk assessment");
        }

        validateTextGrounding(summary, "summary", allowedIds, allowedNumbers);
        validateTextGrounding(recommendedAction, "recommendedAction", allowedIds, allowedNumbers);
    }

    private void validateTextGrounding(
        String text,
        String fieldName,
        Set<String> allowedIds,
        Set<BigDecimal> allowedNumbers
    ) {
        Matcher sigMatcher = SIGNAL_TOKEN_PATTERN.matcher(text);
        while (sigMatcher.find()) {
            String citedId = sigMatcher.group();
            if (!allowedIds.contains(citedId)) {
                throw new InvalidRiskExplanationException(
                    "Field " + fieldName + " referenced unprovided signalId: " + citedId
                );
            }
        }

        Matcher numMatcher = NUMBER_PATTERN.matcher(text);
        while (numMatcher.find()) {
            String rawNum = numMatcher.group().replace(",", "");
            BigDecimal parsed;
            try {
                parsed = new BigDecimal(rawNum);
            } catch (NumberFormatException ex) {
                throw new InvalidRiskExplanationException("Malformed numeric token in " + fieldName + ": " + rawNum, ex);
            }
            boolean match = allowedNumbers.stream().anyMatch(allowed -> allowed.compareTo(parsed) == 0);
            if (!match) {
                throw new InvalidRiskExplanationException(
                    "Field " + fieldName + " cited unprovided number: " + rawNum
                );
            }
        }
    }
}
