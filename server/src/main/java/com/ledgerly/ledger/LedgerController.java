package com.ledgerly.ledger;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Local REST API for core double-entry ledger operations.
 * Uses temporary {@code X-Client-Id} header until JWT authentication is added.
 */
@RestController
@RequestMapping("/api")
public class LedgerController {

    private static final String DEFAULT_REVERSAL_ACTOR = "local-client";

    private final LedgerService ledgerService;

    public LedgerController(LedgerService ledgerService) {
        this.ledgerService = ledgerService;
    }

    @PostMapping("/accounts")
    public ResponseEntity<AccountResult> createAccount(
        @RequestHeader("X-Client-Id") String clientId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody CreateAccountRequest request
    ) {
        AccountResult created = ledgerService.createAccount(new CreateAccountCommand(
            request.accountType(),
            request.currency(),
            clientId,
            clientId,
            requestId
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PostMapping("/transfers")
    public ResponseEntity<TransactionResult> createTransfer(
        @RequestHeader("Idempotency-Key") String idempotencyKey,
        @RequestHeader("X-Client-Id") String clientId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody CreateTransferRequest request
    ) {
        TransactionResult result = ledgerService.transfer(new TransferCommand(
            clientId,
            idempotencyKey,
            request.sourceAccountId(),
            request.destinationAccountId(),
            request.amountMinor(),
            request.memo(),
            requestId
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PostMapping("/transactions/{id}/reverse")
    public ResponseEntity<TransactionResult> reverseTransaction(
        @PathVariable long id,
        @RequestHeader(value = "X-Client-Id", required = false) String clientId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody(required = false) ReverseTransactionRequest request
    ) {
        String actor = clientId != null ? clientId : DEFAULT_REVERSAL_ACTOR;
        String memo = request != null ? request.memo() : null;
        TransactionResult result = ledgerService.reverseTransaction(
            new ReverseTransactionCommand(id, actor, memo, requestId)
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @GetMapping("/accounts/{id}/balance")
    public ResponseEntity<AccountBalanceResult> getAccountBalance(@PathVariable long id) {
        return ResponseEntity.ok(ledgerService.getAccountBalance(id));
    }
}
