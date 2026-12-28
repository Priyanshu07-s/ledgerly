package com.ledgerly.security;

import com.ledgerly.audit.AuditRecordCommand;
import com.ledgerly.audit.AuditService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Authentication endpoint issuing signed JWTs for valid BCrypt credentials.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuditService auditService;

    public AuthController(
        UserRepository userRepository,
        PasswordEncoder passwordEncoder,
        JwtService jwtService,
        AuditService auditService
    ) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.auditService = auditService;
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @Valid @RequestBody LoginRequest request
    ) {
        UserAccount user = userRepository.findByUsername(request.username())
            .filter(UserAccount::enabled)
            .filter(account -> passwordEncoder.matches(request.password(), account.passwordHash()))
            .orElse(null);

        if (user == null) {
            auditService.record(new AuditRecordCommand(
                request.username(),
                "LOGIN_FAILED",
                "USER",
                request.username(),
                requestId,
                Map.of("reason", "invalid_credentials")
            ));
            throw new BadCredentialsException("Invalid username or password");
        }

        LoginResponse response = jwtService.issueToken(user);
        auditService.record(new AuditRecordCommand(
            user.clientId(),
            "LOGIN_SUCCEEDED",
            "USER",
            String.valueOf(user.id()),
            requestId,
            Map.of("role", user.role().name())
        ));
        return ResponseEntity.ok(response);
    }
}
