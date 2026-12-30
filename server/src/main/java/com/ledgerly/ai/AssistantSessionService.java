package com.ledgerly.ai;

import com.ledgerly.ledger.InvalidLedgerRequestException;
import com.ledgerly.ledger.ResourceNotFoundException;
import com.ledgerly.security.AuthenticatedClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Manages ownership-scoped Spring AI {@link SessionService} conversation sessions (PRD A2, A5).
 * Callers can create, resume, and read only sessions owned by their authenticated {@code client_id}.
 */
@Service
public class AssistantSessionService {

    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");

    private final SessionService sessionService;

    public AssistantSessionService(SessionService sessionService) {
        this.sessionService = sessionService;
    }

    public Session resolveOrCreateOwnedSession(AuthenticatedClient caller, String requestedSessionId) {
        if (requestedSessionId == null || requestedSessionId.isBlank()) {
            String generatedId = UUID.randomUUID().toString();
            return sessionService.create(
                CreateSessionRequest.builder()
                    .id(generatedId)
                    .metadata(Map.of(
                        SessionAttributes.PRINCIPAL_NAME, caller.clientId(),
                        "role", caller.role().name()
                    ))
                    .build()
            );
        }

        String normalized = validateSessionId(requestedSessionId);
        Session existing = sessionService.findById(normalized);
        if (existing != null) {
            assertOwnership(caller, existing);
            return existing;
        }

        return sessionService.create(
            CreateSessionRequest.builder()
                .id(normalized)
                .metadata(Map.of(
                    SessionAttributes.PRINCIPAL_NAME, caller.clientId(),
                    "role", caller.role().name()
                ))
                .build()
        );
    }

    public List<SessionSummary> listOwnedSessions(AuthenticatedClient caller) {
        return sessionService.findByMetadata(SessionAttributes.PRINCIPAL_NAME, caller.clientId()).stream()
            .sorted(Comparator.comparing(Session::createdAt).reversed())
            .map(s -> new SessionSummary(s.id(), s.createdAt(), s.expiresAt()))
            .toList();
    }

    public List<SessionMessageView> getOwnedSessionMessages(AuthenticatedClient caller, String sessionId) {
        String normalized = validateSessionId(sessionId);
        Session session = sessionService.findById(normalized);
        if (session == null) {
            throw new ResourceNotFoundException("Assistant session not found: " + normalized);
        }
        assertOwnership(caller, session);

        return sessionService.getActiveMessages(normalized).stream()
            .filter(msg -> msg.getMessageType() == MessageType.USER || msg.getMessageType() == MessageType.ASSISTANT)
            .filter(msg -> msg.getText() != null && !msg.getText().isBlank())
            .map(msg -> new SessionMessageView(msg.getMessageType().name(), msg.getText()))
            .toList();
    }

    public int countActiveEvents(String sessionId) {
        return sessionService.getEvents(sessionId).size();
    }

    private static void assertOwnership(AuthenticatedClient caller, Session session) {
        String owner = SessionAttributes.principalName(session);
        if (owner == null || !owner.equals(caller.clientId())) {
            throw new AccessDeniedException("Access denied to assistant session " + session.id());
        }
    }

    private static String validateSessionId(String sessionId) {
        String trimmed = sessionId.trim();
        if (!SESSION_ID_PATTERN.matcher(trimmed).matches()) {
            throw new InvalidLedgerRequestException(
                "sessionId must match ^[A-Za-z0-9_-]{1,128}$"
            );
        }
        return trimmed;
    }

    public record SessionSummary(
        String sessionId,
        Instant createdAt,
        Instant expiresAt
    ) {
    }

    public record SessionMessageView(
        String role,
        String content
    ) {
    }
}
