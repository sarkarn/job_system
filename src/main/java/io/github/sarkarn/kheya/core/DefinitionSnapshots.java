package io.github.sarkarn.kheya.core;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Keeps the definition each run used (JOB_DEFINITION), as shown by {@link JobFactory#describe()}:
 * credentials masked. A definition is stored once, under the SHA-256 of its canonical JSON; a run
 * records the hash. Jobs written in code describe nothing and get no snapshot.
 */
@Service
public class DefinitionSnapshots {

    private static final JsonMapper CANONICAL = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .build();

    private final JdbcTemplate jdbc;

    public DefinitionSnapshots(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The hash of the job's current definition, or {@code null} if it describes none. */
    public static String hash(JobFactory job) {
        Map<String, Object> definition = job.describe();
        return definition == null ? null : sha256(canonical(definition));
    }

    /** Stores the job's current definition if it is new. @return its hash, or {@code null} */
    public String record(JobFactory job) {
        Map<String, Object> definition = job.describe();
        if (definition == null) {
            return null;
        }
        String json = canonical(definition);
        String hash = sha256(json);
        Integer known = jdbc.queryForObject("SELECT COUNT(*) FROM job_definition WHERE hash = ?", Integer.class, hash);
        if (known == null || known == 0) {
            try {
                jdbc.update("INSERT INTO job_definition (hash, job_name, content, created_at) VALUES (?, ?, ?, ?)",
                        hash, job.jobName(), json, Timestamp.from(Instant.now()));
            } catch (DuplicateKeyException alreadyStored) {
                // another run stored it first
            }
        }
        return hash;
    }

    /** The stored definition with this hash. */
    public Optional<Map<String, Object>> find(String hash) {
        List<String> content = jdbc.queryForList("SELECT content FROM job_definition WHERE hash = ?", String.class, hash);
        return content.stream().findFirst().map(json -> CANONICAL.readValue(json, new TypeReference<>() {
        }));
    }

    static String canonical(Map<String, Object> definition) {
        return CANONICAL.writeValueAsString(definition);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
