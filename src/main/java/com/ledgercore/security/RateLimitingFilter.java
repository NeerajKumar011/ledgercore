package com.ledgercore.security;

import com.ledgercore.api.filter.RequestIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory, bounded-memory per-IP rate limiter protecting /auth/login, /auth/register, and /auth/refresh.
 *
 * <p>Runs early in the filter chain before Spring Security and any BCrypt hashing to prevent CPU exhaustion.
 * Uses request.getRemoteAddr() only; X-Forwarded-For is explicitly ignored as it can be spoofed by untrusted clients.
 * For IPv6 addresses, requests are keyed on the /64 prefix to prevent rotation bypasses.
 * Memory is strictly bounded to MAX_TRACKED_ENTRIES with eviction of expired windows followed by
 * the oldest window start epoch second.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
public class RateLimitingFilter extends OncePerRequestFilter {

    public static final int MAX_TRACKED_ENTRIES = 10_000;
    public static final long WINDOW_SECONDS = 60;

    private int loginLimit;
    private int registerLimit;
    private int refreshLimit;
    private int maxTrackedEntries = MAX_TRACKED_ENTRIES;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicInteger requestCounter = new AtomicInteger();

    public record Window(long windowStartEpochSec, int count) {}

    public RateLimitingFilter(
            @Value("${ledgercore.security.rate-limit.login:10}") int loginLimit,
            @Value("${ledgercore.security.rate-limit.register:5}") int registerLimit,
            @Value("${ledgercore.security.rate-limit.refresh:20}") int refreshLimit,
            ObjectMapper objectMapper,
            Clock clock) {
        this.loginLimit = loginLimit;
        this.registerLimit = registerLimit;
        this.refreshLimit = refreshLimit;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String method = request.getMethod();
        if (!"POST".equalsIgnoreCase(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = normalizePath(request);

        int limit;
        if ("/api/v1/auth/login".equals(path)) {
            limit = loginLimit;
        } else if ("/api/v1/auth/register".equals(path)) {
            limit = registerLimit;
        } else if ("/api/v1/auth/refresh".equals(path)) {
            limit = refreshLimit;
        } else {
            filterChain.doFilter(request, response);
            return;
        }

        long nowSec = clock.instant().getEpochSecond();

        // Evict expired entries every 100 requests or when approaching capacity
        if (requestCounter.incrementAndGet() % 100 == 0 || windows.size() >= maxTrackedEntries) {
            evictExpired(nowSec);
        }

        // Strictly use getRemoteAddr(); never trust X-Forwarded-For directly.
        // IPv6 addresses are keyed on the /64 prefix to prevent rotation bypasses.
        String clientIpKey = extractClientIpKey(request.getRemoteAddr());
        String key = path + ":" + clientIpKey;

        // If map is still full after eviction, prevent memory growth by dropping oldest window start
        if (windows.size() >= maxTrackedEntries && !windows.containsKey(key)) {
            evictOldest();
        }

        Window currentWindow = windows.compute(key, (k, existing) -> {
            if (existing == null || nowSec - existing.windowStartEpochSec() >= WINDOW_SECONDS) {
                return new Window(nowSec, 1);
            }
            return new Window(existing.windowStartEpochSec(), existing.count() + 1);
        });

        if (currentWindow.count() > limit) {
            long retryAfter = Math.max(1, WINDOW_SECONDS - (nowSec - currentWindow.windowStartEpochSec()));
            send429(request, response, retryAfter);
            return;
        }

        filterChain.doFilter(request, response);
    }

    public static String normalizePath(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI();
        } else if (request.getPathInfo() != null) {
            path = path + request.getPathInfo();
        }
        return normalizePathString(path);
    }

    public static String normalizePathString(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String path = rawPath;
        // Strip query string if present
        int queryIdx = path.indexOf('?');
        if (queryIdx >= 0) {
            path = path.substring(0, queryIdx);
        }
        // Strip path parameters (matrix variables after ';')
        int semiIdx = path.indexOf(';');
        if (semiIdx >= 0) {
            path = path.substring(0, semiIdx);
        }
        // URL decode if percent-encoded
        try {
            path = URLDecoder.decode(path, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            // retain raw string on decode failure
        }
        // Strip semicolons again in case %3b was decoded to ';'
        semiIdx = path.indexOf(';');
        if (semiIdx >= 0) {
            path = path.substring(0, semiIdx);
        }
        // Collapse multiple consecutive slashes
        path = path.replaceAll("/+", "/");
        // Strip trailing slash unless root "/"
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    public static String extractClientIpKey(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return "unknown";
        }
        String ip = clientIp.trim();
        // Remove zone/scope ID if present (e.g. fe80::1%eth0)
        int percentIndex = ip.indexOf('%');
        if (percentIndex >= 0) {
            ip = ip.substring(0, percentIndex);
        }
        try {
            InetAddress addr = InetAddress.getByName(ip);
            if (addr instanceof Inet6Address inet6) {
                byte[] bytes = inet6.getAddress();
                // Zero out the lower 64 bits (host identifier) to key on /64 subnet
                for (int i = 8; i < 16; i++) {
                    bytes[i] = 0;
                }
                return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
            }
            return addr.getHostAddress();
        } catch (Exception e) {
            return ip;
        }
    }

    public void evictExpired(long nowSec) {
        windows.entrySet().removeIf(entry -> nowSec - entry.getValue().windowStartEpochSec() >= WINDOW_SECONDS);
    }

    public void evictOldest() {
        while (windows.size() >= maxTrackedEntries) {
            String oldestKey = null;
            long oldestWindowStart = Long.MAX_VALUE;
            for (Map.Entry<String, Window> entry : windows.entrySet()) {
                long start = entry.getValue().windowStartEpochSec();
                if (start < oldestWindowStart) {
                    oldestWindowStart = start;
                    oldestKey = entry.getKey();
                }
            }
            if (oldestKey != null) {
                windows.remove(oldestKey);
            } else {
                break;
            }
        }
    }

    public int getTrackedEntriesCount() {
        return windows.size();
    }

    public void setLoginLimit(int loginLimit) {
        this.loginLimit = loginLimit;
    }

    public void setRegisterLimit(int registerLimit) {
        this.registerLimit = registerLimit;
    }

    public void setRefreshLimit(int refreshLimit) {
        this.refreshLimit = refreshLimit;
    }

    public void setMaxTrackedEntries(int maxTrackedEntries) {
        this.maxTrackedEntries = maxTrackedEntries;
    }

    public int getMaxTrackedEntries() {
        return maxTrackedEntries;
    }

    public void putWindow(String key, Window window) {
        windows.put(key, window);
    }

    public Window getWindow(String key) {
        return windows.get(key);
    }

    public void clear() {
        windows.clear();
        maxTrackedEntries = MAX_TRACKED_ENTRIES;
    }

    private void send429(HttpServletRequest request, HttpServletResponse response, long retryAfter) throws IOException {
        String requestId = (String) request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.TOO_MANY_REQUESTS,
                "Rate limit exceeded. Please try again later."
        );
        problem.setTitle("Too Many Requests");
        problem.setInstance(URI.create(request.getRequestURI()));
        if (requestId != null) {
            problem.setProperty("requestId", requestId);
        }

        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", String.valueOf(retryAfter));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(problem));
    }
}
