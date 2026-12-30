package com.ledgerly.ai;

import com.ledgerly.ai.AssistantSessionService.SessionMessageView;
import com.ledgerly.ai.AssistantSessionService.SessionSummary;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * Authenticated endpoints for the read-only Ask-the-Ledger assistant (PRD A1, A2).
 */
@RestController
@RequestMapping("/api/assistant")
public class AssistantController {

    private final AssistantChatService assistantChatService;
    private final AssistantSessionService assistantSessionService;

    public AssistantController(
        AssistantChatService assistantChatService,
        AssistantSessionService assistantSessionService
    ) {
        this.assistantChatService = assistantChatService;
        this.assistantSessionService = assistantSessionService;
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

    public record ChatRequest(
        @NotBlank(message = "message must not be blank")
        @Size(max = 4000, message = "message must not exceed 4000 characters")
        String message,
        String sessionId
    ) {
    }
}
