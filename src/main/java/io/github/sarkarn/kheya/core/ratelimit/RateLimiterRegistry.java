package io.github.sarkarn.kheya.core.ratelimit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rate limiters shared by name, so that every task calling the same system (an API, say)
 * draws from one budget, across tasks and across concurrent runs. Phase 2 connectors use the
 * connection name as the key.
 */
@Slf4j
@Component
public class RateLimiterRegistry {

    private final Map<String, RateLimiter> limiters = new ConcurrentHashMap<>();

    /**
     * Returns the limiter for this key, creating it on first use. The first caller's rate wins;
     * a later call with a different rate gets the existing limiter and a warning in the log.
     */
    public RateLimiter forKey(String key, int permitsPerMinute) {
        RateLimiter limiter = limiters.computeIfAbsent(key, k -> new RateLimiter(permitsPerMinute));
        if (limiter.permitsPerMinute() != permitsPerMinute) {
            log.warn("Rate limiter '{}' already exists at {}/min; ignoring requested {}/min",
                    key, limiter.permitsPerMinute(), permitsPerMinute);
        }
        return limiter;
    }
}
