package com.ledgerly.ledger;

import com.ledgerly.risk.OutboxRequeueConflictException;
import com.ledgerly.risk.ReviewAlreadyDecidedException;
import com.ledgerly.security.RequestSizeLimitFilter.RequestTooLargeException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

/**
 * Maps ledger domain and validation exceptions to safe HTTP error responses.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final HttpStatusCode UNPROCESSABLE_ENTITY = HttpStatusCode.valueOf(422);

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNotFound(ResourceNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(ApiErrorResponse.of("NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<ApiErrorResponse> handleIdempotencyConflict(IdempotencyConflictException ex) {
        return ResponseEntity.status(UNPROCESSABLE_ENTITY)
            .body(ApiErrorResponse.of("IDEMPOTENCY_CONFLICT", ex.getMessage()));
    }

    @ExceptionHandler(AccountFrozenException.class)
    public ResponseEntity<ApiErrorResponse> handleAccountFrozen(AccountFrozenException ex) {
        return ResponseEntity.status(UNPROCESSABLE_ENTITY)
            .body(ApiErrorResponse.of("ACCOUNT_FROZEN", ex.getMessage()));
    }

    @ExceptionHandler(InsufficientFundsException.class)
    public ResponseEntity<ApiErrorResponse> handleInsufficientFunds(InsufficientFundsException ex) {
        return ResponseEntity.status(UNPROCESSABLE_ENTITY)
            .body(ApiErrorResponse.of("INSUFFICIENT_FUNDS", ex.getMessage()));
    }

    @ExceptionHandler(LedgerOverflowException.class)
    public ResponseEntity<ApiErrorResponse> handleOverflow(LedgerOverflowException ex) {
        return ResponseEntity.status(UNPROCESSABLE_ENTITY)
            .body(ApiErrorResponse.of("LEDGER_OVERFLOW", ex.getMessage()));
    }

    @ExceptionHandler(AlreadyReversedException.class)
    public ResponseEntity<ApiErrorResponse> handleAlreadyReversed(AlreadyReversedException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiErrorResponse.of("ALREADY_REVERSED", ex.getMessage()));
    }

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

    @ExceptionHandler(InvalidLedgerRequestException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidRequest(InvalidLedgerRequestException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(ApiErrorResponse.of("INVALID_REQUEST", ex.getMessage()));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingHeader(MissingRequestHeaderException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(ApiErrorResponse.of("MISSING_HEADER", "Missing required header: " + ex.getHeaderName()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleValidation(MethodArgumentNotValidException ex) {
        String details = ex.getBindingResult().getFieldErrors().stream()
            .map(FieldError::getDefaultMessage)
            .collect(Collectors.joining("; "));
        if (details.isBlank()) {
            details = "Request validation failed";
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(ApiErrorResponse.of("VALIDATION_ERROR", details));
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthentication(AuthenticationException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
            .body(ApiErrorResponse.of("UNAUTHORIZED", "Authentication required"));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiErrorResponse> handleAccessDenied(AccessDeniedException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(ApiErrorResponse.of("FORBIDDEN", ex.getMessage()));
    }

    @ExceptionHandler(RequestTooLargeException.class)
    public ResponseEntity<ApiErrorResponse> handleTooLarge(RequestTooLargeException ex) {
        return ResponseEntity.status(HttpStatusCode.valueOf(413))
            .body(ApiErrorResponse.of("PAYLOAD_TOO_LARGE", ex.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof RequestTooLargeException tooLarge) {
                return handleTooLarge(tooLarge);
            }
            cause = cause.getCause();
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(ApiErrorResponse.of("MALFORMED_REQUEST", "Malformed request body"));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(ApiErrorResponse.of("INVALID_PARAMETER", "Invalid parameter: " + ex.getName()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(Exception ex) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(ApiErrorResponse.of("INTERNAL_ERROR", "Internal server error"));
    }
}
