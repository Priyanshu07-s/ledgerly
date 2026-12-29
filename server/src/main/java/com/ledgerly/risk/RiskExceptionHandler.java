package com.ledgerly.risk;

import com.ledgerly.ledger.ApiErrorResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps risk-layer conflict exceptions to HTTP responses without coupling {@code ledger} to {@code risk}.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RiskExceptionHandler {

    @ExceptionHandler(ReviewAlreadyDecidedException.class)
    public ResponseEntity<ApiErrorResponse> handleReviewAlreadyDecided(ReviewAlreadyDecidedException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiErrorResponse.of("REVIEW_ALREADY_DECIDED", ex.getMessage()));
    }

    @ExceptionHandler(OutboxRequeueConflictException.class)
    public ResponseEntity<ApiErrorResponse> handleOutboxRequeueConflict(OutboxRequeueConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiErrorResponse.of("OUTBOX_EVENT_NOT_FAILED", ex.getMessage()));
    }
}
