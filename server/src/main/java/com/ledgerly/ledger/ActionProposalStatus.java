package com.ledgerly.ledger;

/**
 * Lifecycle state of a server-enforced ADMIN action proposal.
 */
public enum ActionProposalStatus {
    PENDING,
    CONFIRMING,
    EXECUTED,
    REJECTED,
    FAILED,
    EXPIRED
}
