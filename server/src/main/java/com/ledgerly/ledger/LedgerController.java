package com.ledgerly.ledger;

import com.ledgerly.ledger.LedgerReadService.ListAccountsQuery;
import com.ledgerly.ledger.LedgerReadService.SearchTransactionsQuery;
import com.ledgerly.ledger.LedgerReadService.TransactionSearchHit;
import com.ledgerly.ledger.LedgerService.AccountOwnership;
import com.ledgerly.security.AuthenticatedClient;
import com.ledgerly.security.UserRole;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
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

import java.time.Instant;

/**
 * Authenticated REST API for double-entry ledger operations and scoped dashboard queries.
 * Caller {@code client_id} and role are extracted strictly from the verified JWT.
 */
@RestController
@RequestMapping("/api")
public class LedgerController {

    private final LedgerService ledgerService;
    private final LedgerReadService ledgerReadService;

    public LedgerController(LedgerService ledgerService, LedgerReadService ledgerReadService) {
        this.ledgerService = ledgerService;
        this.ledgerReadService = ledgerReadService;
    }

    @GetMapping("/accounts")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'CLIENT')")
    public ResponseEntity<PageResponse<AccountResult>> listAccounts(
        @AuthenticationPrincipal Jwt jwt,
        @RequestParam(value = "status", required = false) AccountStatus status,
        @RequestParam(value = "accountType", required = false) AccountType accountType,
        @RequestParam(value = "ownerClientId", required = false) String ownerClientId,
        @RequestParam(value = "page", required = false) Integer page,
        @RequestParam(value = "size", required = false) Integer size
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        boolean canReadAll = caller.role() == UserRole.ADMIN || caller.role() == UserRole.ANALYST;
        return ResponseEntity.ok(ledgerReadService.listAccountsScoped(
            new ListAccountsQuery(status, accountType, ownerClientId),
            caller.clientId(),
            canReadAll,
            page,
            size
        ));
    }

    @PostMapping("/accounts")
    @PreAuthorize("hasAnyRole('ADMIN', 'CLIENT')")
    public ResponseEntity<AccountResult> createAccount(
        @AuthenticationPrincipal Jwt jwt,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody CreateAccountRequest request
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        String targetOwner = resolveTargetOwner(caller, request.ownerClientId());

        AccountResult created = ledgerService.createAccount(new CreateAccountCommand(
            request.accountType(),
            request.currency(),
            targetOwner,
            caller.clientId(),
            requestId
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PostMapping("/transfers")
    @PreAuthorize("hasAnyRole('ADMIN', 'CLIENT')")
    public ResponseEntity<TransactionResult> createTransfer(
        @AuthenticationPrincipal Jwt jwt,
        @RequestHeader("Idempotency-Key") String idempotencyKey,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody CreateTransferRequest request
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        AccountOwnership source = ledgerService.getAccountOwnership(request.sourceAccountId());
        if (source.system() && caller.role() != UserRole.ADMIN) {
            throw new AccessDeniedException("Only ADMIN may debit the system funding account");
        }
        if (caller.role() == UserRole.CLIENT && !source.ownerClientId().equals(caller.clientId())) {
            throw new AccessDeniedException("Clients may debit only their own accounts");
        }

        TransactionResult result = ledgerService.transfer(new TransferCommand(
            caller.clientId(),
            idempotencyKey,
            request.sourceAccountId(),
            request.destinationAccountId(),
            request.amountMinor(),
            request.memo(),
            requestId
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @GetMapping("/transactions")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'CLIENT')")
    public ResponseEntity<PageResponse<TransactionSearchHit>> listTransactions(
        @AuthenticationPrincipal Jwt jwt,
        @RequestParam(value = "accountId", required = false) Long accountId,
        @RequestParam(value = "status", required = false) TransactionStatus status,
        @RequestParam(value = "from", required = false) Instant from,
        @RequestParam(value = "to", required = false) Instant to,
        @RequestParam(value = "memoContains", required = false) String memoContains,
        @RequestParam(value = "page", required = false) Integer page,
        @RequestParam(value = "size", required = false) Integer size
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        boolean canReadAll = caller.role() == UserRole.ADMIN || caller.role() == UserRole.ANALYST;
        return ResponseEntity.ok(ledgerReadService.listTransactionsScoped(
            new SearchTransactionsQuery(accountId, status, from, to, memoContains, null),
            caller.clientId(),
            canReadAll,
            page,
            size
        ));
    }

    @GetMapping("/transactions/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'CLIENT')")
    public ResponseEntity<TransactionDetailResult> getTransactionDetail(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        boolean canReadAll = caller.role() == UserRole.ADMIN || caller.role() == UserRole.ANALYST;
        return ResponseEntity.ok(ledgerReadService.getTransactionDetailScoped(id, caller.clientId(), canReadAll));
    }

    @PostMapping("/transactions/{id}/reverse")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<TransactionResult> reverseTransaction(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody(required = false) ReverseTransactionRequest request
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        String memo = request != null ? request.memo() : null;
        TransactionResult result = ledgerService.reverseTransaction(
            new ReverseTransactionCommand(id, caller.clientId(), memo, requestId)
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @GetMapping("/accounts/{id}/balance")
    @PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'CLIENT')")
    public ResponseEntity<AccountBalanceResult> getAccountBalance(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        if (caller.role() == UserRole.CLIENT) {
            AccountOwnership ownership = ledgerService.getAccountOwnership(id);
            if (!ownership.ownerClientId().equals(caller.clientId())) {
                throw new AccessDeniedException("Clients may read only their own accounts");
            }
        }
        return ResponseEntity.ok(ledgerService.getAccountBalance(id));
    }

    @PostMapping("/accounts/{id}/freeze")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AccountResult> freezeAccount(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(ledgerService.freezeAccount(id, caller.clientId(), requestId));
    }

    @PostMapping("/accounts/{id}/unfreeze")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AccountResult> unfreezeAccount(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable long id,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId
    ) {
        AuthenticatedClient caller = AuthenticatedClient.from(jwt);
        return ResponseEntity.ok(ledgerService.unfreezeAccount(id, caller.clientId(), requestId));
    }

    private String resolveTargetOwner(AuthenticatedClient caller, String requestedOwner) {
        if (requestedOwner == null) {
            if (caller.role() == UserRole.ADMIN) {
                throw new InvalidLedgerRequestException("ownerClientId is required when ADMIN creates an account");
            }
            return caller.clientId();
        }
        if (requestedOwner.isBlank()) {
            throw new InvalidLedgerRequestException("ownerClientId must not be blank");
        }
        if (caller.role() == UserRole.CLIENT && !requestedOwner.equals(caller.clientId())) {
            throw new AccessDeniedException("Clients may create accounts only for themselves");
        }
        return requestedOwner;
    }
}
