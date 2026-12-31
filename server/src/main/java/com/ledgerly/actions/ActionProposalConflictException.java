package com.ledgerly.actions;

/**
 * Thrown when an action proposal has already been decided or conflicts with current ledger state.
 */
public class ActionProposalConflictException extends RuntimeException {

    private final String code;

    public ActionProposalConflictException(String message) {
        this("PROPOSAL_CONFLICT", message);
    }

    public ActionProposalConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
