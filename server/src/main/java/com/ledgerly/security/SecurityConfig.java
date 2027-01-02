package com.ledgerly.security;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Stateless JWT security configuration enforcing RBAC, request size limits, and rate limits.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties({JwtProperties.class, SecurityLimitsProperties.class, SeedUsersProperties.class})
public class SecurityConfig {

    @Bean
    @ConditionalOnMissingBean
    public Clock securityClock() {
        return Clock.systemUTC();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecretKey jwtSigningKey(JwtProperties jwtProperties) {
        return new SecretKeySpec(jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    public JwtEncoder jwtEncoder(SecretKey jwtSigningKey) {
        return NimbusJwtEncoder.withSecretKey(jwtSigningKey)
            .algorithm(MacAlgorithm.HS256)
            .build();
    }

    @Bean
    public JwtDecoder jwtDecoder(SecretKey jwtSigningKey) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSigningKey)
            .macAlgorithm(MacAlgorithm.HS256)
            .build();
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
            new JwtTimestampValidator(Duration.ZERO)
        );
        decoder.setJwtValidator(validator);
        return decoder;
    }

    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authoritiesConverter = new JwtGrantedAuthoritiesConverter();
        authoritiesConverter.setAuthoritiesClaimName("role");
        authoritiesConverter.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authoritiesConverter);
        converter.setPrincipalClaimName("client_id");
        return converter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
        HttpSecurity http,
        SecurityLimitsProperties limitsProperties,
        ObjectMapper objectMapper,
        Clock securityClock
    ) throws Exception {
        AuthenticationEntryPoint entryPoint = (request, response, authException) ->
            writeError(response, objectMapper, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED", "Authentication required");

        AccessDeniedHandler deniedHandler = (request, response, accessDeniedException) ->
            writeError(response, objectMapper, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN", "Access denied");

        RequestSizeLimitFilter requestSizeLimitFilter =
            new RequestSizeLimitFilter(limitsProperties.getMaxRequestBytes(), objectMapper);
        RateLimitFilter rateLimitFilter =
            new RateLimitFilter(limitsProperties, objectMapper, securityClock);

        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/users/clients").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/accounts").hasAnyRole("ADMIN", "ANALYST", "CLIENT")
                .requestMatchers(HttpMethod.POST, "/api/accounts").hasAnyRole("ADMIN", "CLIENT")
                .requestMatchers(HttpMethod.GET, "/api/transactions", "/api/transactions/*").hasAnyRole("ADMIN", "ANALYST", "CLIENT")
                .requestMatchers(HttpMethod.POST, "/api/transfers").hasAnyRole("ADMIN", "CLIENT")
                .requestMatchers(HttpMethod.GET, "/api/accounts/*/balance").hasAnyRole("ADMIN", "ANALYST", "CLIENT")
                .requestMatchers(HttpMethod.POST, "/api/transactions/*/reverse").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/reconciliation").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/reconciliation/latest").hasAnyRole("ADMIN", "ANALYST")
                .requestMatchers(HttpMethod.POST, "/api/accounts/*/freeze").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/accounts/*/unfreeze").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/reviews", "/api/reviews/*").hasAnyRole("ADMIN", "ANALYST")
                .requestMatchers(HttpMethod.POST, "/api/reviews/*/approve", "/api/reviews/*/reject").hasAnyRole("ADMIN", "ANALYST")
                .requestMatchers(HttpMethod.GET, "/api/outbox/failed").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/outbox/*/requeue").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/assistant/chat").hasAnyRole("ADMIN", "ANALYST", "CLIENT")
                .requestMatchers(HttpMethod.POST, "/api/assistant/proposals/*/confirm", "/api/assistant/proposals/*/reject").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/assistant/proposals/*", "/api/assistant/sessions/*/proposals").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/assistant/sessions", "/api/assistant/sessions/*/messages").hasAnyRole("ADMIN", "ANALYST", "CLIENT")
                .anyRequest().authenticated()
            )
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler(deniedHandler)
            )
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler(deniedHandler)
            )
            .addFilterBefore(requestSizeLimitFilter, SecurityContextHolderFilter.class)
            .addFilterAfter(rateLimitFilter, AuthorizationFilter.class);

        return http.build();
    }

    private static void writeError(
        HttpServletResponse response,
        ObjectMapper objectMapper,
        int status,
        String code,
        String message
    ) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), Map.of(
            "code", code,
            "message", message,
            "timestamp", Instant.now().toString()
        ));
    }
}
