package com.ledgerly.security;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Seeds initial users on startup using BCrypt-hashed passwords supplied via environment variables.
 */
@Component
public class UserSeedInitializer implements ApplicationRunner {

    private final SeedUsersProperties seedUsersProperties;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    public UserSeedInitializer(
        SeedUsersProperties seedUsersProperties,
        UserRepository userRepository,
        PasswordEncoder passwordEncoder
    ) {
        this.seedUsersProperties = seedUsersProperties;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedIfConfigured("admin", "admin", seedUsersProperties.getAdminPassword(), UserRole.ADMIN);
        seedIfConfigured("analyst", "analyst", seedUsersProperties.getAnalystPassword(), UserRole.ANALYST);
        seedIfConfigured("client", "client-1", seedUsersProperties.getClientPassword(), UserRole.CLIENT);
    }

    private void seedIfConfigured(String username, String clientId, String rawPassword, UserRole role) {
        if (rawPassword == null || rawPassword.isBlank()) {
            return;
        }
        String hash = passwordEncoder.encode(rawPassword);
        userRepository.upsertUser(username, clientId, hash, role);
    }
}
