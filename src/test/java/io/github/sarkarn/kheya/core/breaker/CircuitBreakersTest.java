package io.github.sarkarn.kheya.core.breaker;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CircuitBreakersTest {

    private final CircuitBreakers breakers = new CircuitBreakers(
            new KheyaProperties.CircuitBreakerSettings(true, 50, 2, 4, Duration.ofSeconds(30)));
    private final AtomicInteger calls = new AtomicInteger();

    private Object failing() throws Exception {
        calls.incrementAndGet();
        throw new RetryableException("HTTP 503 from GET /customers");
    }

    @Test
    void transientFailures_openTheBreaker_andThenTheSourceIsNotCalled() {
        CircuitBreaker breaker = breakers.forConnection("crm_api", null);
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> CircuitBreakers.call(breaker, this::failing)).hasMessageContaining("HTTP 503");
        }
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        assertThatThrownBy(() -> CircuitBreakers.call(breaker, this::failing))
                .isInstanceOf(RetryableException.class)
                .hasMessage("The circuit breaker of connection 'crm_api' is open: its recent reads failed, so it is not called for now")
                .extracting(ex -> ((RetryableException) ex).getRetryAfter()).isEqualTo(Duration.ofSeconds(30));
        assertThat(calls).hasValue(2);
        assertThat(breakers.forConnection("crm_api", null)).as("shared by every job of the connection").isSameAs(breaker);
    }

    @Test
    void errorsInTheData_doNotCount() throws Exception {
        CircuitBreaker breaker = breakers.forConnection("crm_db", null);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> CircuitBreakers.call(breaker, () -> {
                throw new NonRetryableException("bad record");
            })).isInstanceOf(NonRetryableException.class);
        }
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.getMetrics().getNumberOfBufferedCalls()).as("neither failures nor successes").isZero();
        assertThat(CircuitBreakers.call(breaker, () -> "page")).isEqualTo("page");
    }

    @Test
    void aConnectionsOwnSettings_winOverTheDefaults() {
        assertThat(breakers.forConnection("files", new CircuitBreakerOverride(false, null, null, null, null))).isNull();
        CircuitBreaker before = breakers.forConnection("crm_api", null);
        CircuitBreaker changed = breakers.forConnection("crm_api", new CircuitBreakerOverride(null, 80, 5, 10, 120));
        assertThat(changed).isNotSameAs(before);
        assertThat(changed.getCircuitBreakerConfig().getFailureRateThreshold()).isEqualTo(80f);
        assertThat(changed.getCircuitBreakerConfig().getMinimumNumberOfCalls()).isEqualTo(5);
        assertThat(CircuitBreakers.disabled().forConnection("crm_api", null)).isNull();
        assertThatThrownBy(() -> new CircuitBreakerOverride(null, 0, null, null, null))
                .hasMessageContaining("failureRateThreshold");
    }
}
