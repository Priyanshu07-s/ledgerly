package com.ledgerly.actions;

import com.ledgerly.ledger.ApiErrorResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps action-proposal exceptions to safe fixed HTTP responses without coupling {@code ledger} to {@code actions}.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ActionExceptionHandler {

    @ExceptionHandler(ActionProposalConflictException.class)
    public ResponseEntity<ApiErrorResponse> handleProposalConflict(ActionProposalConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiErrorResponse.of(ex.getCode(), ex.getMessage()));
    }

    @ExceptionHandler(ActionProposalExpiredException.class)
    public ResponseEntity<ApiErrorResponse> handleProposalExpired(ActionProposalExpiredException ex) {
        return ResponseEntity.status(HttpStatus.GONE)
            .body(ApiErrorResponse.of("PROPOSAL_EXPIRED", ex.getMessage()));
    }

    @ExceptionHandler(ActionProposalExecutionException.class)
    public ResponseEntity<ApiErrorResponse> handleProposalExecutionFailure(ActionProposalExecutionException ex) {
        return ResponseEntity.status(ex.getStatus())
            .body(ApiErrorResponse.of(ex.getCode(), ex.getMessage()));
    }
}
