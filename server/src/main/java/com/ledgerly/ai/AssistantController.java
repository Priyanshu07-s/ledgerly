package com.ledgerly.ai;

import com.ledgerly.actions.ActionProposalResult;
import com.ledgerly.actions.ActionProposalService;
import com.ledgerly.ai.AssistantSessionService.SessionMessageView;
import com.ledgerly.ai.AssistantSessionService.SessionSummary;
import com.ledgerly.ledger.InvalidLedgerRequestException;
import com.ledgerly.security.AuthenticatedClient;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/**
 * Authenticated endpoints for Ask-the-Ledger assistant conversations, sessions,
 * and ADMIN-only action proposal confirmations (PRD A1, A2, A4).
 */
@RestController
@RequestMapping("/api/assistant")
public class AssistantController {

    private final AssistantChatService assistantChatService;
    private final AssistantSessionService assistantSessionService;
    private final ActionProposalService actionProposalService;

    public AssistantController(
        AssistantChatService assistantChatService,
        AssistantSessionService assistantSessionService,
        ActionProposalService actionProposalService
    ) {
        this.assistantChatService = assistantChatService;
        this.assistantSessionService = assistantSessionService;
        this.actionProposalService = actionProposalService;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'CLIENT')")
    public Flux<ServerSentEvent<String>> chat(
        @AuthenticationPrincipal Jwt jwt,
        @Valid @RequestBody ChatRequest request
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return assistantChatService.streamChat(caller, request.message(), request.sessionId());
    }

    @GetMapping("/sessions")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'CLIENT')")
    public ResponseEntity<List<SessionSummary>> listSessions(@AuthenticationPrincipal Jwt jwt) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(assistantSessionService.listOwnedSessions(caller));
    }

    @GetMapping("/sessions/{sessionId}/messages")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'CLIENT')")
    public ResponseEntity<List<SessionMessageView>> getSessionMessages(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable String sessionId
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(assistantSessionService.getOwnedSessionMessages(caller, sessionId));
    }

    @GetMapping("/sessions/{sessionId}/proposals")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<ActionProposalResult>> listSessionProposals(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable String sessionId
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(actionProposalService.listSessionProposals(caller, sessionId));
    }

    @GetMapping("/proposals/{proposalId}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ActionProposalResult> getProposal(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long proposalId
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(actionProposalService.getProposal(caller, proposalId));
    }

    @PostMapping("/proposals/{proposalId}/confirm")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ActionProposalResult> confirmProposal(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long proposalId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestBody(required = false) Map<String, Object> body
    ) {
        if (body != null && !body.isEmpty()) {
            throw new InvalidLedgerRequestException(
                "Confirmation must not supply or modify proposal action or target arguments"
            );
        }
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(actionProposalService.confirmProposal(caller, proposalId, requestId));
    }

    @PostMapping("/proposals/{proposalId}/reject")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ActionProposalResult> rejectProposal(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long proposalId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestBody(required = false) Map<String, Object> body
    ) {
        String reason = null;
        if (body != null && !body.isEmpty()) {
            for (String key : body.keySet()) {
                if (!"reason".equals(key)) {
                    throw new InvalidLedgerRequestException(
                        "Rejection cannot supply or modify proposal argument: " + key
                    );
                }
            }
            Object rawReason = body.get("reason");
            if (rawReason != null) {
                if (!(rawReason instanceof String strReason)) {
                    throw new InvalidLedgerRequestException("reason must be a string");
                }
                reason = strReason;
            }
        }
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(actionProposalService.rejectProposal(caller, proposalId, reason, requestId));
    }

    public record ChatRequest(
        @NotBlank(message = "message must not be blank")
        @Size(max = 4000, message = "message must not exceed 4000 characters")
        String message,
        String sessionId
    ) {
    }
}
