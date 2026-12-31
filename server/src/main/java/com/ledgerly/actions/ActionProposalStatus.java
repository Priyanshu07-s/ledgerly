package com.ledgerly.actions;

/**
 * Lifecycle state of a server-enforced ADMIN action proposal.
 */
public enum ActionProposalStatus {
    PENDING,
    EXECUTED,
    REJECTED,
    FAILED,
    EXPIRED
}
