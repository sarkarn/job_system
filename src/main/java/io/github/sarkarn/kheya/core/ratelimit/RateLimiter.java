package io.github.sarkarn.kheya.core.ratelimit;

import io.github.sarkarn.kheya.core.retry.Sleeper;

import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Token bucket: allows {@code permitsPerMinute} calls per minute, with a burst of up to one
 * second's worth (at least one call). {@link #acquire()} blocks until a call is allowed.
 * Thread-safe; waiting callers are served in arrival order.
 */
public final class RateLimiter {

    private final int permitsPerMinute;
    private final double nanosPerPermit;
    private final double capacity;
    private final LongSupplier nanoClock;
    private final Sleeper sleeper;
    private final ReentrantLock lock = new ReentrantLock(true);

    private double tokens;
    private long lastRefill;

    public RateLimiter(int permitsPerMinute) {
        this(permitsPerMinute, System::nanoTime, Sleeper.THREAD_SLEEP);
    }

    RateLimiter(int permitsPerMinute, LongSupplier nanoClock, Sleeper sleeper) {
        if (permitsPerMinute < 1) {
            throw new IllegalArgumentException("permitsPerMinute must be at least 1, was " + permitsPerMinute);
        }
        this.permitsPerMinute = permitsPerMinute;
        this.nanosPerPermit = 60e9 / permitsPerMinute;
        this.capacity = Math.max(1.0, permitsPerMinute / 60.0);
        this.nanoClock = nanoClock;
        this.sleeper = sleeper;
        this.tokens = capacity;
        this.lastRefill = nanoClock.getAsLong();
    }

    public int permitsPerMinute() {
        return permitsPerMinute;
    }

    /** Blocks until one call is allowed, then takes it. */
    public void acquire() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            refill();
            if (tokens >= 1) {
                tokens -= 1;
                return;
            }
            long waitNanos = (long) Math.ceil((1 - tokens) * nanosPerPermit);
            sleeper.sleep(Duration.ofNanos(waitNanos));
            // The token that accrued while we waited is the one we take.
            tokens = 0;
            lastRefill = nanoClock.getAsLong();
        } finally {
            lock.unlock();
        }
    }

    private void refill() {
        long now = nanoClock.getAsLong();
        tokens = Math.min(capacity, tokens + (now - lastRefill) / nanosPerPermit);
        lastRefill = now;
    }
}
