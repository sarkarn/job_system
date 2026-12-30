package io.github.sarkarn.kheya;

import io.github.sarkarn.kheya.config.KheyaProperties;

import java.time.Duration;
import java.util.List;

/** KheyaProperties for tests that build components by hand: the defaults, with a few settings changed. */
public final class TestProperties {

    private TestProperties() {
    }

    public static KheyaProperties with(Duration maxDuration, KheyaProperties.Notification notification) {
        return new KheyaProperties("local",
                new KheyaProperties.TaskSettings(1, List.of(Duration.ZERO), 0, Duration.ZERO, true),
                new KheyaProperties.PoolSettings(1, 1, 1),
                new KheyaProperties.Definitions("classpath:job-definitions/"),
                new KheyaProperties.RunSettings(4, 100, Duration.ofMinutes(1), maxDuration),
                new KheyaProperties.Retention(Duration.ofDays(90), "-"),
                new KheyaProperties.Security(List.of()),
                notification,
                new KheyaProperties.Scheduling(true),
                new KheyaProperties.CircuitBreakerSettings(true, 50, 10, 20, Duration.ofSeconds(60)));
    }
}
