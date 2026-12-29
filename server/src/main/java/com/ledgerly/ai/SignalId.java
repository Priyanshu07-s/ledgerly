package com.ledgerly.ai;

/**
 * Canonical identifiers for the deterministic R2 risk signals passed to the explanation model.
 */
public final class SignalId {

    public static final String VELOCITY = "SIG_VELOCITY";
    public static final String AMOUNT_ZSCORE = "SIG_AMOUNT_ZSCORE";
    public static final String NEW_COUNTERPARTY = "SIG_NEW_COUNTERPARTY";
    public static final String ROUND_NUMBER = "SIG_ROUND_NUMBER";
    public static final String UNUSUAL_HOUR = "SIG_UNUSUAL_HOUR";

    private SignalId() {
    }
}
