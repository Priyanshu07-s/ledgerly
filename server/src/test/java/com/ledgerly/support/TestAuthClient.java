package com.ledgerly.support;

import com.ledgerly.security.LoginResponse;
import com.ledgerly.security.UserRepository;
import com.ledgerly.security.UserRole;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared test helper for user registration and JWT login over HTTP.
 */
public final class TestAuthClient {

    private TestAuthClient() {
    }

    public static String loginForToken(
        HttpClient httpClient,
        ObjectMapper objectMapper,
        int port,
        String username,
        String password
    ) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", password));
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/auth/login"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        LoginResponse login = objectMapper.readValue(resp.body(), LoginResponse.class);
        return login.accessToken();
    }

    public static String registerAndLogin(
        UserRepository userRepository,
        PasswordEncoder passwordEncoder,
        HttpClient httpClient,
        ObjectMapper objectMapper,
        int port,
        String username,
        String clientId,
        UserRole role,
        String rawPassword
    ) throws Exception {
        userRepository.upsertUser(username, clientId, passwordEncoder.encode(rawPassword), role);
        return loginForToken(httpClient, objectMapper, port, username, rawPassword);
    }

    public static void ensureClientUser(UserRepository userRepository, String clientId) {
        ensureClientUser(userRepository, clientId, clientId);
    }

    public static void ensureClientUser(UserRepository userRepository, String username, String clientId) {
        if (!userRepository.existsEnabledClientByClientId(clientId)) {
            userRepository.upsertUser(username, clientId, "{test-placeholder}", UserRole.CLIENT);
        }
    }
}
