package com.ledgerly.actions;

import com.ledgerly.audit.AuditRecordCommand;
import com.ledgerly.audit.AuditService;
import com.ledgerly.ledger.AccountFrozenException;
import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountStatus;
import com.ledgerly.ledger.AlreadyReversedException;
import com.ledgerly.ledger.InsufficientFundsException;
import com.ledgerly.ledger.InvalidLedgerRequestException;
import com.ledgerly.ledger.LedgerOverflowException;
import com.ledgerly.ledger.LedgerService;
import com.ledgerly.ledger.ResourceNotFoundException;
import com.ledgerly.ledger.ReverseTransactionCommand;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.ledger.TransactionStatus;
import com.ledgerly.security.AuthenticatedClient;
import com.ledgerly.security.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Server-enforced lifecycle for ADMIN action proposals (PRD A4).
 * Tool calls only persist PENDING proposals. Confirmation runs in a single atomic transaction
 * (lock -> recheck -> audit -> execute via LedgerService -> mark EXECUTED); on any rollback,
 * FAILED state and fixed error messages are recorded afterwards in a dedicated transaction.
 */
@Service
public class ActionProposalService {

    private static final Logger log = LoggerFactory.getLogger(ActionProposalService.class);
    private static final int MAX_REASON_LENGTH = 500;
    private static final HttpStatusCode UNPROCESSABLE_ENTITY = HttpStatusCode.valueOf(422);

    private static final RowMapper<ActionProposalResult> PROPOSAL_MAPPER = (rs, rowNum) -> new ActionProposalResult(
        rs.getLong("id"),
        rs.getString("session_id"),
        rs.getString("admin_client_id"),
        ActionProposalType.valueOf(rs.getString("action_type")),
        rs.getLong("target_id"),
        rs.getString("proposed_reason"),
        ActionProposalStatus.valueOf(rs.getString("status")),
        rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
        toInstantOrNull(rs.getObject("decided_at", OffsetDateTime.class)),
        rs.getString("decided_by"),
        rs.getString("decision_reason"),
        rs.getString("result_entity_type"),
        rs.getString("result_entity_id"),
        rs.getString("error_code"),
        rs.getString("error_message")
    );

    private static final String SELECT_ALL_COLUMNS =
        """
        SELECT id, session_id, admin_client_id, action_type, target_id, proposed_reason, status,
               expires_at, created_at, decided_at, decided_by, decision_reason,
               result_entity_type, result_entity_id, error_code, error_message
          FROM assistant_action_proposals
        """;

    private final JdbcTemplate jdbcTemplate;
    private final LedgerService ledgerService;
    private final AuditService auditService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public ActionProposalService(
        JdbcTemplate jdbcTemplate,
        LedgerService ledgerService,
        AuditService auditService,
        PlatformTransactionManager transactionManager,
        Clock clock
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.ledgerService = ledgerService;
        this.auditService = auditService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Transactional
    public ActionProposalResult proposeFreezeAccount(
        AuthenticatedClient caller,
        String sessionId,
        long accountId,
        String reason,
        Duration ttl
    ) {
        requireAdmin(caller);
        assertOwnedSession(caller, sessionId);
        if (accountId <= 0) {
            throw new IllegalArgumentException("accountId must be positive");
        }
        String normalizedReason = normalizeReason(reason, "reason");
        Duration effectiveTtl = requirePositiveTtl(ttl);

        AccountStateRow account = loadAccountState(accountId, false);
        if (account.system()) {
            throw new InvalidLedgerRequestException("Cannot freeze or unfreeze system account " + accountId);
        }
        if (account.status() == AccountStatus.FROZEN) {
            throw new ActionProposalConflictException(
                "ACCOUNT_ALREADY_FROZEN",
                "Target account is already frozen"
            );
        }

        return insertProposal(
            caller,
            sessionId,
            ActionProposalType.FREEZE_ACCOUNT,
            accountId,
            normalizedReason,
            effectiveTtl
        );
    }

    @Transactional
    public ActionProposalResult proposeReverseTransaction(
        AuthenticatedClient caller,
        String sessionId,
        long transactionId,
        String reason,
        Duration ttl
    ) {
        requireAdmin(caller);
        assertOwnedSession(caller, sessionId);
        if (transactionId <= 0) {
            throw new IllegalArgumentException("transactionId must be positive");
        }
        String normalizedReason = normalizeReason(reason, "reason");
        Duration effectiveTtl = requirePositiveTtl(ttl);

        TransactionStatus status = loadTransactionStatus(transactionId);
        if (status == TransactionStatus.REVERSAL) {
            throw new InvalidLedgerRequestException("Cannot reverse a reversal transaction: " + transactionId);
        }
        if (status == TransactionStatus.REVERSED) {
            throw new AlreadyReversedException(transactionId);
        }

        return insertProposal(
            caller,
            sessionId,
            ActionProposalType.REVERSE_TRANSACTION,
            transactionId,
            normalizedReason,
            effectiveTtl
        );
    }

    public ActionProposalResult confirmProposal(
        AuthenticatedClient caller,
        long proposalId,
        String requestId
    ) {
        requireAdmin(caller);
        if (proposalId <= 0) {
            throw new InvalidLedgerRequestException("proposalId must be positive");
        }
        String effectiveRequestId = normalizeRequestId(requestId, proposalId);
        AtomicBoolean enteredExecution = new AtomicBoolean(false);

        try {
            ConfirmOutcome outcome = transactionTemplate.execute(status ->
                executeConfirmationAtomically(caller, proposalId, effectiveRequestId, enteredExecution)
            );
            if (outcome == null) {
                throw new IllegalStateException("Failed to execute action proposal confirmation");
            }
            if (outcome.expired()) {
                throw new ActionProposalExpiredException(proposalId);
            }
            return outcome.proposal();
        } catch (RuntimeException ex) {
            if (!enteredExecution.get()) {
                throw ex;
            }
            FixedFailure failure = classifyFailure(ex);
            log.warn(
                "Action proposal {} failed during confirmation execution (code={}, status={})",
                proposalId,
                failure.code(),
                failure.status().value(),
                ex
            );
            transactionTemplate.executeWithoutResult(status ->
                markExecutionFailed(caller, proposalId, effectiveRequestId, failure)
            );
            throw new ActionProposalExecutionException(failure.status(), failure.code(), failure.fixedMessage());
        }
    }

    @Transactional(noRollbackFor = ActionProposalExpiredException.class)
    public ActionProposalResult rejectProposal(
        AuthenticatedClient caller,
        long proposalId,
        String decisionReason,
        String requestId
    ) {
        requireAdmin(caller);
        if (proposalId <= 0) {
            throw new InvalidLedgerRequestException("proposalId must be positive");
        }
        String normalizedDecisionReason = normalizeReason(decisionReason, "decisionReason");
        String effectiveRequestId = normalizeRequestId(requestId, proposalId);

        ActionProposalResult locked = lockProposalForAdmin(caller, proposalId);
        if (locked.status() == ActionProposalStatus.EXPIRED) {
            throw new ActionProposalExpiredException(proposalId);
        }
        if (locked.status() != ActionProposalStatus.PENDING) {
            throw new ActionProposalConflictException(
                "PROPOSAL_ALREADY_DECIDED",
                "Action proposal " + proposalId + " is already " + locked.status()
            );
        }

        Instant now = clock.instant();
        if (!now.isBefore(locked.expiresAt())) {
            markExpired(caller, locked, now, effectiveRequestId);
            throw new ActionProposalExpiredException(proposalId);
        }

        ActionProposalResult rejected = jdbcTemplate.queryForObject(
            """
            UPDATE assistant_action_proposals
               SET status = 'REJECTED',
                   decided_at = ?,
                   decided_by = ?,
                   decision_reason = ?
             WHERE id = ? AND status = 'PENDING'
            RETURNING id, session_id, admin_client_id, action_type, target_id, proposed_reason, status,
                      expires_at, created_at, decided_at, decided_by, decision_reason,
                      result_entity_type, result_entity_id, error_code, error_message
            """,
            PROPOSAL_MAPPER,
            Timestamp.from(now),
            caller.clientId(),
            normalizedDecisionReason,
            proposalId
        );
        if (rejected == null) {
            throw new ActionProposalConflictException(
                "PROPOSAL_ALREADY_DECIDED",
                "Action proposal " + proposalId + " is no longer pending"
            );
        }

        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("sessionId", rejected.sessionId());
        auditDetails.put("actionType", rejected.actionType().name());
        auditDetails.put("targetId", rejected.targetId());
        if (normalizedDecisionReason != null) {
            auditDetails.put("decisionReason", normalizedDecisionReason);
        }

        auditService.record(new AuditRecordCommand(
            caller.clientId(),
            "ACTION_PROPOSAL_REJECTED",
            "ACTION_PROPOSAL",
            String.valueOf(proposalId),
            effectiveRequestId,
            auditDetails
        ));

        return rejected;
    }

    @Transactional(readOnly = true)
    public ActionProposalResult getProposal(AuthenticatedClient caller, long proposalId) {
        requireAdmin(caller);
        List<ActionProposalResult> rows = jdbcTemplate.query(
            SELECT_ALL_COLUMNS + " WHERE id = ?",
            PROPOSAL_MAPPER,
            proposalId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Action proposal " + proposalId + " not found");
        }
        ActionProposalResult proposal = rows.getFirst();
        assertProposalOwnership(caller, proposal);
        return proposal;
    }

    @Transactional(readOnly = true)
    public List<ActionProposalResult> listSessionProposals(AuthenticatedClient caller, String sessionId) {
        requireAdmin(caller);
        assertOwnedSession(caller, sessionId);
        return jdbcTemplate.query(
            SELECT_ALL_COLUMNS + " WHERE session_id = ? AND admin_client_id = ? ORDER BY created_at DESC, id DESC",
            PROPOSAL_MAPPER,
            sessionId,
            caller.clientId()
        );
    }

    private ConfirmOutcome executeConfirmationAtomically(
        AuthenticatedClient caller,
        long proposalId,
        String requestId,
        AtomicBoolean enteredExecution
    ) {
        ActionProposalResult locked = lockProposalForAdmin(caller, proposalId);
        if (locked.status() == ActionProposalStatus.EXPIRED) {
            throw new ActionProposalExpiredException(proposalId);
        }
        if (locked.status() != ActionProposalStatus.PENDING) {
            throw new ActionProposalConflictException(
                "PROPOSAL_ALREADY_DECIDED",
                "Action proposal " + proposalId + " is already " + locked.status()
            );
        }

        Instant now = clock.instant();
        if (!now.isBefore(locked.expiresAt())) {
            markExpired(caller, locked, now, requestId);
            return new ConfirmOutcome(locked, true);
        }

        enteredExecution.set(true);

        Map<String, Object> confirmDetails = new LinkedHashMap<>();
        confirmDetails.put("sessionId", locked.sessionId());
        confirmDetails.put("actionType", locked.actionType().name());
        confirmDetails.put("targetId", locked.targetId());
        if (locked.proposedReason() != null) {
            confirmDetails.put("proposedReason", locked.proposedReason());
        }
        auditService.record(new AuditRecordCommand(
            caller.clientId(),
            "ACTION_PROPOSAL_CONFIRMED",
            "ACTION_PROPOSAL",
            String.valueOf(proposalId),
            requestId,
            confirmDetails
        ));

        String resultEntityType;
        String resultEntityId;
        switch (locked.actionType()) {
            case FREEZE_ACCOUNT -> {
                AccountStateRow account = loadAccountState(locked.targetId(), true);
                if (account.system()) {
                    throw new InvalidLedgerRequestException(
                        "Cannot freeze or unfreeze system account " + locked.targetId()
                    );
                }
                if (account.status() == AccountStatus.FROZEN) {
                    throw new ActionProposalConflictException(
                        "ACCOUNT_ALREADY_FROZEN",
                        "Target account is already frozen"
                    );
                }
                AccountResult frozen = ledgerService.freezeAccount(locked.targetId(), caller.clientId(), requestId);
                resultEntityType = "ACCOUNT";
                resultEntityId = String.valueOf(frozen.id());
            }
            case REVERSE_TRANSACTION -> {
                TransactionResult reversal = ledgerService.reverseTransaction(
                    new ReverseTransactionCommand(
                        locked.targetId(),
                        caller.clientId(),
                        locked.proposedReason(),
                        requestId
                    )
                );
                resultEntityType = "TRANSACTION";
                resultEntityId = String.valueOf(reversal.id());
            }
            default -> throw new IllegalStateException("Unsupported action type: " + locked.actionType());
        }

        ActionProposalResult executed = jdbcTemplate.queryForObject(
            """
            UPDATE assistant_action_proposals
               SET status = 'EXECUTED',
                   decided_at = ?,
                   decided_by = ?,
                   result_entity_type = ?,
                   result_entity_id = ?
             WHERE id = ? AND status = 'PENDING'
            RETURNING id, session_id, admin_client_id, action_type, target_id, proposed_reason, status,
                      expires_at, created_at, decided_at, decided_by, decision_reason,
                      result_entity_type, result_entity_id, error_code, error_message
            """,
            PROPOSAL_MAPPER,
            Timestamp.from(now),
            caller.clientId(),
            resultEntityType,
            resultEntityId,
            proposalId
        );
        if (executed == null) {
            throw new IllegalStateException("Failed to finalize executed proposal " + proposalId);
        }

        auditService.record(new AuditRecordCommand(
            caller.clientId(),
            "ACTION_PROPOSAL_EXECUTED",
            "ACTION_PROPOSAL",
            String.valueOf(proposalId),
            requestId,
            Map.of(
                "sessionId", locked.sessionId(),
                "actionType", locked.actionType().name(),
                "targetId", locked.targetId(),
                "resultEntityType", resultEntityType,
                "resultEntityId", resultEntityId
            )
        ));

        return new ConfirmOutcome(executed, false);
    }

    private void markExecutionFailed(
        AuthenticatedClient caller,
        long proposalId,
        String requestId,
        FixedFailure failure
    ) {
        ActionProposalResult locked = lockProposalForAdmin(caller, proposalId);
        if (locked.status() != ActionProposalStatus.PENDING) {
            return;
        }

        Instant now = clock.instant();
        int updated = jdbcTemplate.update(
            """
            UPDATE assistant_action_proposals
               SET status = 'FAILED',
                   decided_at = ?,
                   decided_by = ?,
                   error_code = ?,
                   error_message = ?,
                   decision_reason = ?
             WHERE id = ? AND status = 'PENDING'
            """,
            Timestamp.from(now),
            caller.clientId(),
            failure.code(),
            failure.fixedMessage(),
            failure.fixedMessage(),
            proposalId
        );
        if (updated != 1) {
            return;
        }

        Map<String, Object> confirmDetails = new LinkedHashMap<>();
        confirmDetails.put("sessionId", locked.sessionId());
        confirmDetails.put("actionType", locked.actionType().name());
        confirmDetails.put("targetId", locked.targetId());
        auditService.record(new AuditRecordCommand(
            caller.clientId(),
            "ACTION_PROPOSAL_CONFIRMED",
            "ACTION_PROPOSAL",
            String.valueOf(proposalId),
            requestId,
            confirmDetails
        ));

        auditService.record(new AuditRecordCommand(
            caller.clientId(),
            "ACTION_PROPOSAL_FAILED",
            "ACTION_PROPOSAL",
            String.valueOf(proposalId),
            requestId,
            Map.of(
                "sessionId", locked.sessionId(),
                "actionType", locked.actionType().name(),
                "targetId", locked.targetId(),
                "errorCode", failure.code(),
                "errorMessage", failure.fixedMessage()
            )
        ));
    }

    private void markExpired(
        AuthenticatedClient caller,
        ActionProposalResult proposal,
        Instant now,
        String requestId
    ) {
        String msg = "Action proposal expired before confirmation";
        jdbcTemplate.update(
            """
            UPDATE assistant_action_proposals
               SET status = 'EXPIRED',
                   decided_at = ?,
                   decided_by = ?,
                   decision_reason = ?,
                   error_code = 'PROPOSAL_EXPIRED',
                   error_message = ?
             WHERE id = ? AND status = 'PENDING'
            """,
            Timestamp.from(now),
            caller.clientId(),
            msg,
            msg,
            proposal.proposalId()
        );

        auditService.record(new AuditRecordCommand(
            caller.clientId(),
            "ACTION_PROPOSAL_EXPIRED",
            "ACTION_PROPOSAL",
            String.valueOf(proposal.proposalId()),
            requestId,
            Map.of(
                "sessionId", proposal.sessionId(),
                "actionType", proposal.actionType().name(),
                "targetId", proposal.targetId(),
                "expiresAt", proposal.expiresAt().toString()
            )
        ));
    }

    private ActionProposalResult insertProposal(
        AuthenticatedClient caller,
        String sessionId,
        ActionProposalType actionType,
        long targetId,
        String proposedReason,
        Duration ttl
    ) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(ttl);
        ActionProposalResult inserted = jdbcTemplate.queryForObject(
            """
            INSERT INTO assistant_action_proposals
                (session_id, admin_client_id, action_type, target_id, proposed_reason, status, expires_at, created_at)
            VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?)
            RETURNING id, session_id, admin_client_id, action_type, target_id, proposed_reason, status,
                      expires_at, created_at, decided_at, decided_by, decision_reason,
                      result_entity_type, result_entity_id, error_code, error_message
            """,
            PROPOSAL_MAPPER,
            sessionId,
            caller.clientId(),
            actionType.name(),
            targetId,
            proposedReason,
            Timestamp.from(expiresAt),
            Timestamp.from(now)
        );
        if (inserted == null) {
            throw new IllegalStateException("Failed to persist assistant action proposal");
        }

        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("sessionId", sessionId);
        auditDetails.put("actionType", actionType.name());
        auditDetails.put("targetId", targetId);
        auditDetails.put("expiresAt", expiresAt.toString());
        if (proposedReason != null) {
            auditDetails.put("proposedReason", proposedReason);
        }

        auditService.record(new AuditRecordCommand(
            caller.clientId(),
            "ACTION_PROPOSAL_CREATED",
            "ACTION_PROPOSAL",
            String.valueOf(inserted.proposalId()),
            null,
            auditDetails
        ));

        return inserted;
    }

    private ActionProposalResult lockProposalForAdmin(AuthenticatedClient caller, long proposalId) {
        List<ActionProposalResult> rows = jdbcTemplate.query(
            SELECT_ALL_COLUMNS + " WHERE id = ? FOR UPDATE",
            PROPOSAL_MAPPER,
            proposalId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Action proposal " + proposalId + " not found");
        }
        ActionProposalResult proposal = rows.getFirst();
        assertProposalOwnership(caller, proposal);
        return proposal;
    }

    private void assertProposalOwnership(AuthenticatedClient caller, ActionProposalResult proposal) {
        if (!caller.clientId().equals(proposal.adminClientId())) {
            throw new AccessDeniedException("Only the proposing ADMIN may access this action proposal");
        }
        assertOwnedSession(caller, proposal.sessionId());
    }

    private void assertOwnedSession(AuthenticatedClient caller, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new InvalidLedgerRequestException("sessionId must not be blank");
        }
        List<String> owners = jdbcTemplate.query(
            """
            SELECT i.attr_value
              FROM ai_session s
              LEFT JOIN ai_session_index i
                ON i.session_id = s.id AND i.attr_name = 'principalName'
             WHERE s.id = ?
            """,
            (rs, rowNum) -> rs.getString("attr_value"),
            sessionId
        );
        if (owners.isEmpty()) {
            throw new ResourceNotFoundException("Assistant session not found");
        }
        String owner = owners.getFirst();
        if (owner == null || !owner.equals(caller.clientId())) {
            throw new AccessDeniedException("Access denied to assistant session " + sessionId);
        }
    }

    private AccountStateRow loadAccountState(long accountId, boolean forUpdate) {
        String sql = "SELECT id, status, is_system FROM accounts WHERE id = ?" + (forUpdate ? " FOR UPDATE" : "");
        List<AccountStateRow> rows = jdbcTemplate.query(
            sql,
            (rs, rowNum) -> new AccountStateRow(
                rs.getLong("id"),
                AccountStatus.valueOf(rs.getString("status")),
                rs.getBoolean("is_system")
            ),
            accountId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Account " + accountId + " not found");
        }
        return rows.getFirst();
    }

    private TransactionStatus loadTransactionStatus(long transactionId) {
        List<TransactionStatus> rows = jdbcTemplate.query(
            "SELECT status FROM transactions WHERE id = ?",
            (rs, rowNum) -> TransactionStatus.valueOf(rs.getString("status")),
            transactionId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Transaction " + transactionId + " not found");
        }
        return rows.getFirst();
    }

    private static void requireAdmin(AuthenticatedClient caller) {
        if (caller == null || caller.role() != UserRole.ADMIN) {
            throw new AccessDeniedException("ADMIN role is required for action proposals");
        }
    }

    private static Duration requirePositiveTtl(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("Proposal TTL must be positive");
        }
        return ttl;
    }

    private static String normalizeReason(String reason, String fieldName) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String trimmed = reason.trim();
        if (trimmed.length() > MAX_REASON_LENGTH) {
            throw new InvalidLedgerRequestException(
                fieldName + " exceeds maximum length of " + MAX_REASON_LENGTH
            );
        }
        return trimmed;
    }

    private static String normalizeRequestId(String requestId, long proposalId) {
        if (requestId != null && !requestId.isBlank()) {
            return requestId.trim();
        }
        return "assistant-proposal-" + proposalId;
    }

    private static FixedFailure classifyFailure(RuntimeException ex) {
        if (ex instanceof AlreadyReversedException) {
            return new FixedFailure(
                HttpStatus.CONFLICT,
                "ALREADY_REVERSED",
                "Target transaction has already been reversed"
            );
        }
        if (ex instanceof ActionProposalConflictException conflict) {
            if ("ACCOUNT_ALREADY_FROZEN".equals(conflict.getCode())) {
                return new FixedFailure(
                    HttpStatus.CONFLICT,
                    "ACCOUNT_ALREADY_FROZEN",
                    "Target account is already frozen"
                );
            }
            return new FixedFailure(
                HttpStatus.CONFLICT,
                "PROPOSAL_CONFLICT",
                "Target state conflicts with proposed action"
            );
        }
        if (ex instanceof AccountFrozenException) {
            return new FixedFailure(
                UNPROCESSABLE_ENTITY,
                "ACCOUNT_FROZEN",
                "Target account is frozen"
            );
        }
        if (ex instanceof InsufficientFundsException) {
            return new FixedFailure(
                UNPROCESSABLE_ENTITY,
                "INSUFFICIENT_FUNDS",
                "Insufficient funds for reversal"
            );
        }
        if (ex instanceof LedgerOverflowException) {
            return new FixedFailure(
                UNPROCESSABLE_ENTITY,
                "LEDGER_OVERFLOW",
                "Ledger balance overflow"
            );
        }
        if (ex instanceof ResourceNotFoundException) {
            return new FixedFailure(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Target record was not found"
            );
        }
        if (ex instanceof InvalidLedgerRequestException) {
            return new FixedFailure(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Target cannot be modified by this proposal"
            );
        }
        return new FixedFailure(
            HttpStatus.INTERNAL_SERVER_ERROR,
            "EXECUTION_ERROR",
            "Proposal execution failed"
        );
    }

    private static Instant toInstantOrNull(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private record AccountStateRow(long id, AccountStatus status, boolean system) {
    }

    private record ConfirmOutcome(ActionProposalResult proposal, boolean expired) {
    }

    private record FixedFailure(HttpStatusCode status, String code, String fixedMessage) {
    }
}
