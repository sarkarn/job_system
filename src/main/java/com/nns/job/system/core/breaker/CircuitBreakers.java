package com.nns.job.system.core.breaker;

import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.error.RetryableException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * One circuit breaker per source connection, shared by every job that reads from it. When enough
 * recent reads failed with a transient error (the connection is down or overloaded), the breaker
 * opens: reads fail at once with a {@link RetryableException}, without calling the source, until
 * the wait is over; then a few trial reads decide whether it closes again. Errors in the data
 * itself do not count.
 */
@Slf4j
@Component
public class CircuitBreakers {

    /** The settings a breaker was made with. */
    private record Settings(int failureRateThreshold, int minimumCalls, int slidingWindowSize, Duration waitInOpenState) {
    }

    private record Entry(Settings settings, CircuitBreaker breaker) {
    }

    private final JobSystemProperties.CircuitBreakerSettings defaults;
    private final Map<String, Entry> breakers = new ConcurrentHashMap<>();

    @Autowired
    public CircuitBreakers(JobSystemProperties properties) {
        this(properties.circuitBreaker());
    }

    public CircuitBreakers(JobSystemProperties.CircuitBreakerSettings defaults) {
        this.defaults = defaults;
    }

    /** No breakers at all. */
    public static CircuitBreakers disabled() {
        return new CircuitBreakers(new JobSystemProperties.CircuitBreakerSettings(false, 50, 10, 20, Duration.ofSeconds(60)));
    }

    /**
     * The breaker of this connection, or null if breakers are off for it. Its settings are the
     * connection's own over the defaults; if they changed (definitions reloaded), the connection
     * gets a new, closed breaker.
     */
    public CircuitBreaker forConnection(String connection, CircuitBreakerOverride override) {
        CircuitBreakerOverride own = override == null ? new CircuitBreakerOverride(null, null, null, null, null) : override;
        boolean enabled = own.enabled() != null ? own.enabled() : defaults.enabled();
        if (!enabled) {
            return null;
        }
        Settings settings = new Settings(
                own.failureRateThreshold() != null ? own.failureRateThreshold() : defaults.failureRateThreshold(),
                own.minimumCalls() != null ? own.minimumCalls() : defaults.minimumCalls(),
                own.slidingWindowSize() != null ? own.slidingWindowSize() : defaults.slidingWindowSize(),
                own.waitSeconds() != null ? Duration.ofSeconds(own.waitSeconds()) : defaults.waitInOpenState());
        return breakers.compute(connection, (name, existing) ->
                existing != null && existing.settings().equals(settings) ? existing : new Entry(settings, create(name, settings))
        ).breaker();
    }

    private static CircuitBreaker create(String connection, Settings settings) {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .failureRateThreshold(settings.failureRateThreshold())
                .minimumNumberOfCalls(settings.minimumCalls())
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(Math.max(settings.slidingWindowSize(), settings.minimumCalls()))
                .waitDurationInOpenState(settings.waitInOpenState())
                .permittedNumberOfCallsInHalfOpenState(1)
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .recordException(CircuitBreakers::isConnectionFailure)
                // Otherwise Resilience4j counts other errors as successes: they say nothing either way.
                .ignoreException(error -> !isConnectionFailure(error))
                .build();
        CircuitBreaker breaker = CircuitBreaker.of(connection, config);
        breaker.getEventPublisher().onStateTransition(event -> {
            switch (event.getStateTransition().getToState()) {
                case OPEN -> log.warn("Circuit breaker of connection '{}' opened: reads fail at once for {}",
                        connection, settings.waitInOpenState());
                case HALF_OPEN -> log.info("Circuit breaker of connection '{}' is trying the connection again", connection);
                case CLOSED -> log.info("Circuit breaker of connection '{}' closed: the connection works again", connection);
                default -> log.info("Circuit breaker of connection '{}': {}", connection, event.getStateTransition());
            }
        });
        return breaker;
    }

    /** Transient failures of the connection count; errors in the data, cancellations and the like do not. */
    static boolean isConnectionFailure(Throwable error) {
        return error instanceof RetryableException || error instanceof IOException;
    }

    /**
     * Calls {@code call} through the breaker, or directly if {@code breaker} is null.
     *
     * @throws RetryableException if the breaker is open; it suggests retrying after the breaker's wait
     */
    public static <T> T call(CircuitBreaker breaker, Callable<T> call) throws Exception {
        if (breaker == null) {
            return call.call();
        }
        if (!breaker.tryAcquirePermission()) {
            Duration wait = Duration.ofMillis(breaker.getCircuitBreakerConfig().getWaitIntervalFunctionInOpenState().apply(1));
            throw new RetryableException("The circuit breaker of connection '" + breaker.getName()
                    + "' is open: its recent reads failed, so it is not called for now", null, wait);
        }
        long start = System.nanoTime();
        try {
            T result = call.call();
            breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            return result;
        } catch (Exception ex) {
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, ex);
            throw ex;
        } catch (Error error) {
            breaker.releasePermission();
            throw error;
        }
    }
}
