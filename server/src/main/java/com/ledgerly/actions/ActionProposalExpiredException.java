package com.ledgerly.actions;

/**
 * Thrown when an ADMIN attempts to confirm or reject an action proposal after its expiry timestamp.
 */
public class ActionProposalExpiredException extends RuntimeException {

    public ActionProposalExpiredException(long proposalId) {
        super("Action proposal " + proposalId + " has expired");
    }
}
