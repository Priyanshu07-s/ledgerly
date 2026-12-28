package com.ledgerly.risk;

import com.ledgerly.security.AuthenticatedClient;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST endpoints for inspecting and deciding flagged HIGH-risk transactions (PRD R6).
 */
@RestController
@RequestMapping("/api/reviews")
public class ReviewController {

    private final ReviewQueueService reviewQueueService;

    public ReviewController(ReviewQueueService reviewQueueService) {
        this.reviewQueueService = reviewQueueService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST')")
    public ResponseEntity<List<ReviewItemResult>> listReviews(
        @RequestParam(value = "status", required = false) ReviewStatus status
    ) {
        return ResponseEntity.ok(reviewQueueService.listReviews(status));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST')")
    public ResponseEntity<ReviewItemResult> getReview(@PathVariable long id) {
        return ResponseEntity.ok(reviewQueueService.getReview(id));
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST')")
    public ResponseEntity<ReviewItemResult> approveReview(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody ReviewDecisionRequest request
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(reviewQueueService.decide(
            id,
            ReviewStatus.APPROVED,
            request.reason(),
            caller.clientId(),
            requestId
        ));
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST')")
    public ResponseEntity<ReviewItemResult> rejectReview(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody ReviewDecisionRequest request
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(reviewQueueService.decide(
            id,
            ReviewStatus.REJECTED,
            request.reason(),
            caller.clientId(),
            requestId
        ));
    }
}
