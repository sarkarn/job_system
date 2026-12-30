package io.github.sarkarn.kheya.ops;

import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Locks shared by every application node, kept in the SHEDLOCK table, so that timed work (a
 * schedule slot, the sweep, the clean-up) is done by one node, not by each. Lock times use the
 * database clock.
 */
@Slf4j
@Component
public class ClusterLocks {

    private static final int MAX_NAME = 64;

    private final LockProvider provider;

    @Autowired
    public ClusterLocks(JdbcTemplate jdbc) {
        this(new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(jdbc)
                .usingDbTime()
                .build()));
    }

    ClusterLocks(LockProvider provider) {
        this.provider = provider;
    }

    /** For tests and single-node use without a database: every lock is granted. */
    public static ClusterLocks local() {
        return new ClusterLocks(config -> Optional.of(() -> { }));
    }

    /**
     * Runs the task if no node holds the lock, holding it meanwhile.
     *
     * @param atMostFor  how long the lock lasts if this node dies while holding it
     * @param atLeastFor how long the lock stays held after the task, so that other nodes whose
     *                   clocks fire a little later skip the same slot
     * @return whether the task ran
     */
    public boolean runExclusively(String name, Duration atMostFor, Duration atLeastFor, Runnable task) {
        Optional<SimpleLock> lock = provider.lock(new LockConfiguration(Instant.now(), lockName(name), atMostFor, atLeastFor));
        if (lock.isEmpty()) {
            log.debug("Skipped '{}': another node holds its lock", name);
            return false;
        }
        try {
            task.run();
        } finally {
            lock.get().unlock();
        }
        return true;
    }

    /** The name as stored: SHEDLOCK.NAME holds 64 characters, so a longer name is shortened with its hash. */
    static String lockName(String name) {
        if (name.length() <= MAX_NAME) {
            return name;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            String hash = HexFormat.of().formatHex(digest, 0, 12);
            return name.substring(0, MAX_NAME - hash.length() - 1) + "#" + hash;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
