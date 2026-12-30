package io.github.sarkarn.kheya.core.retry;

import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Calls an action, retrying it as a {@link RetryPolicy} allows. Used for whole tasks and, in
 * pipeline jobs, for each page read and batch write.
 */
@Slf4j
public final class Retrier {

    private final RetryPolicy policy;
    private final Sleeper sleeper;
    private final Consumer<Exception> onRetry;

    public Retrier(RetryPolicy policy, Sleeper sleeper) {
        this(policy, sleeper, error -> {
        });
    }

    /** @param onRetry told about each failure that is about to be retried (for metrics) */
    public Retrier(RetryPolicy policy, Sleeper sleeper, Consumer<Exception> onRetry) {
        this.policy = policy;
        this.sleeper = sleeper;
        this.onRetry = onRetry;
    }

    public <T> T call(String what, Callable<T> action) throws Exception {
        return call(what, action, attempt -> {
        });
    }

    /**
     * @param what      describes the action in log messages
     * @param onAttempt told the number (1-based) of each attempt before it starts
     */
    public <T> T call(String what, Callable<T> action, IntConsumer onAttempt) throws Exception {
        int maxAttempts = policy.maxAttempts();
        for (int attempt = 1; ; attempt++) {
            onAttempt.accept(attempt);
            try {
                return action.call();
            } catch (Exception ex) {
                // An interrupted thread means the run was cancelled: stop, even if the action wrapped the
                // InterruptedException in an exception the policy would otherwise retry.
                if (attempt >= maxAttempts || !policy.shouldRetry(ex) || ex instanceof InterruptedException
                        || Thread.currentThread().isInterrupted()) {
                    throw ex;
                }
                Duration delay = policy.delayBeforeRetry(attempt, ex, ThreadLocalRandom.current().nextDouble());
                log.warn("{} failed (attempt {}/{}), retrying in {}: {}", what, attempt, maxAttempts, delay, ex.toString());
                onRetry.accept(ex);
                sleeper.sleep(delay);
            }
        }
    }
}
