package com.ledgerly.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Configurable per-minute rate limiter applied to {@code POST /api/auth/login}
 * and {@code POST /api/transfers}.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final SecurityLimitsProperties limitsProperties;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();

    public RateLimitFilter(SecurityLimitsProperties limitsProperties, ObjectMapper objectMapper) {
        this.limitsProperties = limitsProperties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request,
        HttpServletResponse response,
        FilterChain filterChain
    ) throws ServletException, IOException {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = request.getRequestURI();
        if ("/api/auth/login".equals(path)) {
            String key = "login:" + request.getRemoteAddr();
            if (!tryAcquire(key, limitsProperties.getRateLimit().getLoginPerMinute())) {
                writeRateLimited(response);
                return;
            }
        } else if ("/api/transfers".equals(path)) {
            String key = "transfer:" + resolveCallerKey(request);
            if (!tryAcquire(key, limitsProperties.getRateLimit().getTransferPerMinute())) {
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
        long currentMinute = Instant.now().getEpochSecond() / 60L;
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
            "timestamp", Instant.now().toString()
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
