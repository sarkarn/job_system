package io.github.sarkarn.kheya.secret;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves secret references in connection configs. A reference is a map with the single key
 * {@code secret}: {@code password: {secret: pg-password}}. Its value is the Spring property
 * {@code secret.pg-password}, which Spring Boot also finds as the environment variable
 * {@code SECRET_PG_PASSWORD}; a Key Vault or Vault property source can provide it too.
 *
 * <p>Secrets are resolved when a run opens a connection, never when definitions are loaded,
 * so they don't sit in the loaded definitions.
 */
@Component
public class SecretResolver {

    public static final String PREFIX = "secret.";
    private static final String MASK = "******";

    private final Environment environment;

    public SecretResolver(Environment environment) {
        this.environment = environment;
    }

    /** @throws NonRetryableException if the secret is not set */
    public String get(String name) {
        String value = environment.getProperty(PREFIX + name);
        if (value == null) {
            throw new NonRetryableException("Secret '" + name + "' is not set (property " + PREFIX + name
                    + " or environment variable " + envVarName(name) + ")");
        }
        return value;
    }

    /** A copy of {@code config} with every secret reference replaced by its value. */
    public Map<String, Object> resolve(Map<String, Object> config) {
        return transform(config, true);
    }

    /** A copy of {@code config} with secret references shown as a mask, for display. */
    public Map<String, Object> mask(Map<String, Object> config) {
        return transform(config, false);
    }

    public static String envVarName(String name) {
        return (PREFIX + name).toUpperCase().replaceAll("[^A-Z0-9]", "_");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> transform(Map<String, Object> map, boolean resolve) {
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> copy.put(key, transformValue(value, resolve)));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private Object transformValue(Object value, boolean resolve) {
        if (value instanceof Map<?, ?> map) {
            if (map.size() == 1 && map.get("secret") instanceof String name) {
                return resolve ? get(name) : MASK;
            }
            return transform((Map<String, Object>) map, resolve);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            list.forEach(item -> copy.add(transformValue(item, resolve)));
            return copy;
        }
        return value;
    }
}
