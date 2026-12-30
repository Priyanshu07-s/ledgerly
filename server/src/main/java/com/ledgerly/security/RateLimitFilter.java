package com.ledgerly.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Configurable per-minute rate limiter applied to {@code POST /api/auth/login}
 * and {@code POST /api/transfers} using Spring's PathPattern request matching.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final RequestMatcher LOGIN_MATCHER =
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/auth/login");
    private static final RequestMatcher TRANSFER_MATCHER =
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/transfers");
    private static final RequestMatcher CHAT_MATCHER =
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/assistant/chat");

    private final SecurityLimitsProperties limitsProperties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();

    public RateLimitFilter(
        SecurityLimitsProperties limitsProperties,
        ObjectMapper objectMapper,
        Clock clock
    ) {
        this.limitsProperties = limitsProperties;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request,
        HttpServletResponse response,
        FilterChain filterChain
    ) throws ServletException, IOException {
        if (LOGIN_MATCHER.matches(request)) {
            String key = "login:" + request.getRemoteAddr();
            if (!tryAcquire(key, limitsProperties.getRateLimit().getLoginPerMinute())) {
                writeRateLimited(response);
                return;
            }
        } else if (TRANSFER_MATCHER.matches(request)) {
            String key = "transfer:" + resolveCallerKey(request);
            if (!tryAcquire(key, limitsProperties.getRateLimit().getTransferPerMinute())) {
                writeRateLimited(response);
                return;
            }
        } else if (CHAT_MATCHER.matches(request)) {
            String key = "chat:" + resolveCallerKey(request);
            if (!tryAcquire(key, limitsProperties.getRateLimit().getChatPerMinute())) {
                writeRateLimited(response);
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    private String resolveCallerKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Jwt jwt) {
            String clientId = jwt.getClaimAsString("client_id");
            if (clientId != null && !clientId.isBlank()) {
                return clientId;
            }
        }
        return request.getRemoteAddr();
    }

    private boolean tryAcquire(String key, int limitPerMinute) {
        long currentMinute = clock.instant().getEpochSecond() / 60L;
        WindowCounter counter = counters.computeIfAbsent(key, ignored -> new WindowCounter(currentMinute));
        return counter.tryAcquire(currentMinute, limitPerMinute);
    }

    private void writeRateLimited(HttpServletResponse response) throws IOException {
        response.setStatus(429);
        response.setHeader("Retry-After", "60");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), Map.of(
            "code", "RATE_LIMITED",
            "message", "Rate limit exceeded",
            "timestamp", clock.instant().toString()
        ));
    }

    private static final class WindowCounter {
        private long windowMinute;
        private int count;

        private WindowCounter(long windowMinute) {
            this.windowMinute = windowMinute;
        }

        private synchronized boolean tryAcquire(long currentMinute, int limit) {
            if (currentMinute != windowMinute) {
                windowMinute = currentMinute;
                count = 0;
            }
            if (count >= limit) {
                return false;
            }
            count++;
            return true;
        }
    }
}
