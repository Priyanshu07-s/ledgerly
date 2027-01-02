package com.ledgerly.ai;

import com.ledgerly.actions.ActionProposalConflictException;
import com.ledgerly.actions.ActionProposalResult;
import com.ledgerly.actions.ActionProposalService;
import com.ledgerly.ledger.AlreadyReversedException;
import com.ledgerly.ledger.InvalidLedgerRequestException;
import com.ledgerly.ledger.ResourceNotFoundException;
import com.ledgerly.security.AuthenticatedClient;
import com.ledgerly.security.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.security.access.AccessDeniedException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Per-request ADMIN-only action proposal tools exposed to the Spring AI ChatClient (PRD A4).
 * Tool calls never mutate ledger state directly; they only create immutable PENDING proposals
 * scoped to the server-authenticated ADMIN and session ID for separate explicit confirmation.
 */
public class AdminActionTools {

    private static final Logger log = LoggerFactory.getLogger(AdminActionTools.class);

    private final AuthenticatedClient caller;
    private final String sessionId;
    private final ActionProposalService actionProposalService;
    private final AssistantProperties properties;
    private final AssistantMetricsService metricsService;
    private final LedgerAssistantTools sharedReadTools;
    private final Consumer<ActionProposalResult> proposalRecorder;

    public AdminActionTools(
        AuthenticatedClient caller,
        String sessionId,
        ActionProposalService actionProposalService,
        AssistantProperties properties,
        AssistantMetricsService metricsService,
        LedgerAssistantTools sharedReadTools,
        Consumer<ActionProposalResult> proposalRecorder
    ) {
        if (caller == null || caller.role() != UserRole.ADMIN) {
            throw new AccessDeniedException("ADMIN role is required for assistant action tools");
        }
        this.caller = caller;
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
        this.actionProposalService = actionProposalService;
        this.properties = properties;
        this.metricsService = metricsService;
        this.sharedReadTools = sharedReadTools;
        this.proposalRecorder = proposalRecorder;
    }

    @Tool(
        name = "freezeAccount",
        description = "Create a pending ADMIN confirmation proposal to freeze a non-system account. Does NOT execute the freeze; requires explicit confirmation via the confirmation endpoint."
    )
    public PendingProposalResponse freezeAccount(
        @ToolParam(description = "Positive numeric non-system account ID to freeze.") long accountId,
        @ToolParam(description = "Optional reason for freezing the account (max 500 chars).", required = false) String reason
    ) {
        sharedReadTools.beginToolCall("freezeAccount");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("accountId", accountId);
        args.put("reason", reason);
        sharedReadTools.recordInvocation("freezeAccount", args);
        try {
            if (accountId <= 0) {
                throw new IllegalArgumentException("accountId must be a positive integer");
            }
            ActionProposalResult proposal = actionProposalService.proposeFreezeAccount(
                caller,
                sessionId,
                accountId,
                reason,
                Duration.ofSeconds(properties.getProposalTtlSeconds())
            );
            metricsService.recordToolCall("freezeAccount", caller.role(), "ok");
            if (proposalRecorder != null) {
                proposalRecorder.accept(proposal);
            }
            return PendingProposalResponse.from(proposal);
        } catch (AccessDeniedException ex) {
            metricsService.recordToolCall("freezeAccount", caller.role(), "denied");
            throw sharedReadTools.translateAccessDenied(
                "freezeAccount",
                ex,
                "Access denied: action tools require ADMIN role."
            );
        } catch (RuntimeException ex) {
            metricsService.recordToolCall("freezeAccount", caller.role(), "error");
            throw translateActionFailure("freezeAccount", ex);
        }
    }

    @Tool(
        name = "reverseTransaction",
        description = "Create a pending ADMIN confirmation proposal to reverse a posted transaction. Does NOT execute the reversal; requires explicit confirmation via the confirmation endpoint."
    )
    public PendingProposalResponse reverseTransaction(
        @ToolParam(description = "Positive numeric posted transaction ID to reverse.") long transactionId,
        @ToolParam(description = "Optional reversal memo (max 500 chars).", required = false) String reason
    ) {
        sharedReadTools.beginToolCall("reverseTransaction");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("transactionId", transactionId);
        args.put("reason", reason);
        sharedReadTools.recordInvocation("reverseTransaction", args);
        try {
            if (transactionId <= 0) {
                throw new IllegalArgumentException("transactionId must be a positive integer");
            }
            ActionProposalResult proposal = actionProposalService.proposeReverseTransaction(
                caller,
                sessionId,
                transactionId,
                reason,
                Duration.ofSeconds(properties.getProposalTtlSeconds())
            );
            metricsService.recordToolCall("reverseTransaction", caller.role(), "ok");
            if (proposalRecorder != null) {
                proposalRecorder.accept(proposal);
            }
            return PendingProposalResponse.from(proposal);
        } catch (AccessDeniedException ex) {
            metricsService.recordToolCall("reverseTransaction", caller.role(), "denied");
            throw sharedReadTools.translateAccessDenied(
                "reverseTransaction",
                ex,
                "Access denied: action tools require ADMIN role."
            );
        } catch (RuntimeException ex) {
            metricsService.recordToolCall("reverseTransaction", caller.role(), "error");
            throw translateActionFailure("reverseTransaction", ex);
        }
    }

    private RuntimeException translateActionFailure(String toolName, RuntimeException ex) {
        if (ex instanceof AssistantToolLimitException) {
            return ex;
        }
        if (ex instanceof AlreadyReversedException) {
            log.info("Assistant tool {} conflict for role={}: {}", toolName, caller.role(), ex.getMessage());
            return new IllegalStateException("Target transaction is already reversed.");
        }
        if (ex instanceof ActionProposalConflictException conflict) {
            log.info("Assistant tool {} conflict for role={}: {}", toolName, caller.role(), ex.getMessage());
            String msg = "ACCOUNT_ALREADY_FROZEN".equals(conflict.getCode())
                ? "Target account is already frozen."
                : "Target state conflicts with proposed action.";
            return new IllegalStateException(msg);
        }
        if (ex instanceof InvalidLedgerRequestException) {
            log.info("Assistant tool {} rejected for role={}: {}", toolName, caller.role(), ex.getMessage());
            return new IllegalArgumentException("Invalid proposal target or reason.");
        }
        if (ex instanceof ResourceNotFoundException) {
            log.info("Assistant tool {} missing target for role={}: {}", toolName, caller.role(), ex.getMessage());
            return new ResourceNotFoundException("Requested record was not found.");
        }
        if (ex instanceof IllegalArgumentException) {
            return sharedReadTools.translateFailure(toolName, ex);
        }
        log.warn("Assistant tool {} failed for role={}", toolName, caller.role(), ex);
        return new IllegalStateException("Tool execution failed.");
    }

    public record PendingProposalResponse(
        long proposalId,
        String actionType,
        long targetId,
        String status,
        String expiresAt,
        boolean confirmationRequired,
        String confirmEndpoint,
        String message
    ) {
        static PendingProposalResponse from(ActionProposalResult proposal) {
            String endpoint = "/api/assistant/proposals/" + proposal.proposalId() + "/confirm";
            return new PendingProposalResponse(
                proposal.proposalId(),
                proposal.actionType().name(),
                proposal.targetId(),
                proposal.status().name(),
                proposal.expiresAt().toString(),
                true,
                endpoint,
                "Pending proposal " + proposal.proposalId()
                    + " created and NOT executed. Confirm explicitly at " + endpoint + "."
            );
        }
    }
}
