package io.github.sarkarn.kheya.core.ratelimit;

import io.github.sarkarn.kheya.core.retry.Sleeper;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimiterTest {

    /** A clock that only moves when the limiter "sleeps" or the test advances it. */
    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final List<Duration> sleeps = new ArrayList<>();
    private final Sleeper fakeSleeper = duration -> {
        sleeps.add(duration);
        nanos.addAndGet(duration.toNanos());
    };

    private RateLimiter limiter(int perMinute) {
        return new RateLimiter(perMinute, nanos::get, fakeSleeper);
    }

    @Test
    void sixtyPerMinute_allowsOneCallPerSecond() throws Exception {
        RateLimiter limiter = limiter(60);

        limiter.acquire();
        limiter.acquire();
        limiter.acquire();

        assertThat(sleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(1));
    }

    @Test
    void highRates_allowABurstOfOneSecondsWorth() throws Exception {
        RateLimiter limiter = limiter(600); // 10 per second

        for (int i = 0; i < 10; i++) {
            limiter.acquire();
        }
        assertThat(sleeps).isEmpty();

        limiter.acquire();
        assertThat(sleeps).containsExactly(Duration.ofMillis(100));
    }

    @Test
    void idleTime_refillsTheBucket_upToItsCapacity() throws Exception {
        RateLimiter limiter = limiter(600);
        for (int i = 0; i < 10; i++) {
            limiter.acquire();
        }

        nanos.addAndGet(Duration.ofMinutes(5).toNanos()); // long idle: still only one second's worth
        for (int i = 0; i < 10; i++) {
            limiter.acquire();
        }
        assertThat(sleeps).isEmpty();

        limiter.acquire();
        assertThat(sleeps).hasSize(1);
    }

    @Test
    void rateBelowOne_isRejected() {
        assertThatThrownBy(() -> new RateLimiter(0)).hasMessageContaining("permitsPerMinute");
    }

    @Test
    void registry_sharesOneLimiterPerKey() {
        RateLimiterRegistry registry = new RateLimiterRegistry();

        RateLimiter first = registry.forKey("customers_api", 600);

        assertThat(registry.forKey("customers_api", 600)).isSameAs(first);
        assertThat(registry.forKey("customers_api", 60)).isSameAs(first); // first rate wins
        assertThat(registry.forKey("orders_api", 600)).isNotSameAs(first);
    }
}
