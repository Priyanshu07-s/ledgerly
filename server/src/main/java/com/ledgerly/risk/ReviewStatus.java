package com.ledgerly.risk;

/**
 * Lifecycle states for a flagged HIGH-risk transaction in the review queue (PRD R6).
 */
public enum ReviewStatus {
    PENDING,
    APPROVED,
    REJECTED
}
