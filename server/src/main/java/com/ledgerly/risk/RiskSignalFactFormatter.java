package com.ledgerly.risk;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * Formats deterministic, plain-language facts for each triggered R2 risk signal
 * so assessments record clear human-readable reasons even when no LLM is configured.
 */
public final class RiskSignalFactFormatter {

    private RiskSignalFactFormatter() {
    }

    public static String formatVelocityFact(long count, int windowMinutes, int minCountThreshold) {
        String transferWord = count == 1 ? "transfer" : "transfers";
        String minuteWord = windowMinutes == 1 ? "minute" : "minutes";
        String comparison = count == minCountThreshold
            ? "reached the threshold of " + minCountThreshold
            : "exceeded the threshold of " + minCountThreshold;
        return String.format(
            Locale.ROOT,
            "High transfer velocity: %d outgoing %s in the last %d %s %s.",
            count, transferWord, windowMinutes, minuteWord, comparison
        );
    }

    public static String formatZScoreFact(
        long amountMinor,
        BigDecimal zScore,
        long historyCount,
        BigDecimal meanMinor,
        BigDecimal stdDevMinor,
        BigDecimal zThreshold
    ) {
        String priorWord = historyCount == 1 ? "prior transfer" : "prior transfers";
        String comparison = zScore.compareTo(zThreshold) == 0
            ? "reached the threshold of " + zThreshold
            : "exceeded the threshold of " + zThreshold;
        return String.format(
            Locale.ROOT,
            "Unusual transfer amount: amount %d has z-score %s across %d %s (mean %s, std dev %s), which %s.",
            amountMinor, zScore, historyCount, priorWord, meanMinor, stdDevMinor, comparison
        );
    }

    public static String formatNewCounterpartyFact(long sourceAccountId, long destinationAccountId) {
        return String.format(
            Locale.ROOT,
            "New counterparty: account %d is paying account %d, and this source has never paid this destination before.",
            sourceAccountId, destinationAccountId
        );
    }

    public static String formatRoundNumberFact(long amountMinor, long divisorMinor) {
        return String.format(
            Locale.ROOT,
            "Round-number amount: transfer amount %d is a whole multiple of %d.",
            amountMinor, divisorMinor
        );
    }

    public static String formatUnusualHourFact(long localHour, String timeZone, int startHour, int endHour) {
        return String.format(
            Locale.ROOT,
            "Unusual transfer hour: transfer occurred at hour %d in %s, which is inside the unusual window from hour %d inclusive to hour %d exclusive.",
            localHour, timeZone, startHour, endHour
        );
    }
}
