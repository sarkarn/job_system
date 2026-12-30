package io.github.sarkarn.kheya.core.retry;

import java.time.Duration;

/** Waits. Production uses {@link #THREAD_SLEEP}; tests pass one that records instead of waiting. */
@FunctionalInterface
public interface Sleeper {

    Sleeper THREAD_SLEEP = duration -> {
        if (!duration.isNegative() && !duration.isZero()) {
            Thread.sleep(duration);
        }
    };

    void sleep(Duration duration) throws InterruptedException;
}
