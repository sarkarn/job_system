package io.github.sarkarn.kheya.core.retry;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RecordRejectedException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryPolicyTest {

    private static final Duration S1 = Duration.ofSeconds(1);
    private static final Duration S2 = Duration.ofSeconds(2);
    private static final Duration S4 = Duration.ofSeconds(4);

    private static RetryPolicy policy(double jitter, Duration maxDelay, boolean retryUnclassified) {
        return new RetryPolicy(5, List.of(S1, S2, S4), jitter, maxDelay, retryUnclassified);
    }

    @Test
    void errorClass_decidesWhetherToRetry() {
        RetryPolicy retryAll = policy(0, Duration.ofMinutes(1), true);
        RetryPolicy classifiedOnly = policy(0, Duration.ofMinutes(1), false);

        assertThat(classifiedOnly.shouldRetry(new RetryableException("503"))).isTrue();
        assertThat(retryAll.shouldRetry(new NonRetryableException("401"))).isFalse();
        assertThat(retryAll.shouldRetry(new RecordRejectedException("42", "bad email"))).isFalse();
        assertThat(retryAll.shouldRetry(new InterruptedException())).isFalse();
        assertThat(retryAll.shouldRetry(new AssertionError())).isFalse();

        assertThat(retryAll.shouldRetry(new IOException("reset"))).isTrue();
        assertThat(classifiedOnly.shouldRetry(new IOException("reset"))).isFalse();
    }

    @Test
    void delay_followsTheBackoff_andRepeatsTheLastEntry() {
        RetryPolicy policy = policy(0, Duration.ofMinutes(1), true);
        RuntimeException error = new RuntimeException();

        assertThat(policy.delayBeforeRetry(1, error, 0.9)).isEqualTo(S1);
        assertThat(policy.delayBeforeRetry(2, error, 0.9)).isEqualTo(S2);
        assertThat(policy.delayBeforeRetry(3, error, 0.9)).isEqualTo(S4);
        assertThat(policy.delayBeforeRetry(9, error, 0.9)).isEqualTo(S4);
    }

    @Test
    void jitter_addsUpToItsFractionOfTheDelay() {
        RetryPolicy policy = policy(0.25, Duration.ofMinutes(1), true);
        RuntimeException error = new RuntimeException();

        assertThat(policy.delayBeforeRetry(3, error, 0.0)).isEqualTo(S4);
        assertThat(policy.delayBeforeRetry(3, error, 0.5)).isEqualTo(Duration.ofMillis(4500));
        assertThat(policy.delayBeforeRetry(3, error, 0.999)).isLessThanOrEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void retryAfter_raisesTheDelay_butNeverLowersIt() {
        RetryPolicy policy = policy(0, Duration.ofMinutes(1), true);

        assertThat(policy.delayBeforeRetry(1, new RetryableException("429", null, Duration.ofSeconds(30)), 0))
                .isEqualTo(Duration.ofSeconds(30));
        assertThat(policy.delayBeforeRetry(3, new RetryableException("429", null, Duration.ofMillis(10)), 0))
                .isEqualTo(S4);
    }

    @Test
    void maxDelay_capsEverything_includingRetryAfter() {
        RetryPolicy policy = policy(0, Duration.ofSeconds(3), true);

        assertThat(policy.delayBeforeRetry(3, new RuntimeException(), 0)).isEqualTo(Duration.ofSeconds(3));
        assertThat(policy.delayBeforeRetry(1, new RetryableException("429", null, Duration.ofHours(1)), 0))
                .isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void invalidSettings_areRejected() {
        assertThatThrownBy(() -> new RetryPolicy(0, List.of(S1), 0, S1, true))
                .hasMessageContaining("maxAttempts");
        assertThatThrownBy(() -> new RetryPolicy(1, List.of(), 0, S1, true))
                .hasMessageContaining("backoff");
        assertThatThrownBy(() -> new RetryPolicy(1, List.of(S1.negated()), 0, S1, true))
                .hasMessageContaining("negative");
        assertThatThrownBy(() -> new RetryPolicy(1, List.of(S1), 1.5, S1, true))
                .hasMessageContaining("jitter");
    }

    @Test
    void noRetry_allowsOneAttempt() {
        assertThat(RetryPolicy.noRetry().maxAttempts()).isEqualTo(1);
        assertThat(RetryPolicy.noRetry().shouldRetry(new RuntimeException())).isFalse();
    }
}
