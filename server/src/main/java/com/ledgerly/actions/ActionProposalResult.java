package com.ledgerly.actions;

import java.time.Instant;

/**
 * Immutable snapshot of a server-enforced ADMIN action proposal and its outcome.
 */
public record ActionProposalResult(
    long proposalId,
    String sessionId,
    String adminClientId,
    ActionProposalType actionType,
    long targetId,
    String proposedReason,
    ActionProposalStatus status,
    Instant expiresAt,
    Instant createdAt,
    Instant decidedAt,
    String decidedBy,
    String decisionReason,
    String resultEntityType,
    String resultEntityId,
    String errorCode,
    String errorMessage
) {
}
