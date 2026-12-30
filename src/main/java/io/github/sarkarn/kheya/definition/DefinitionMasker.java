package io.github.sarkarn.kheya.definition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns a job definition into a map that is safe to show: values that may be credentials are
 * replaced by a mask. Secret references ({@code {secret: name}}) are kept, since they name a
 * secret without holding it. Masked are:
 * <ul>
 *   <li>any value whose key looks like a credential (password, secret, token, api key, ...)</li>
 *   <li>every header value, and every {@code auth} field except its type and public settings</li>
 *   <li>the password in a URL ({@code //user:password@host}) and credential-like query parameters
 *       ({@code ?api_key=...})</li>
 * </ul>
 */
public final class DefinitionMasker {

    public static final String MASK = "******";

    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i).*(password|passwd|pwd|secret|token|api[_-]?key|credential|authorization|private[_-]?key|cookie).*");
    private static final Pattern URL_KEY = Pattern.compile("(?i).*ur[li]$");
    private static final Pattern URL_PASSWORD = Pattern.compile("(//[^/:@\\s]+:)[^@/\\s]+@");
    private static final Pattern QUERY_CREDENTIAL = Pattern.compile(
            "(?i)([?&;](?:[a-z0-9_.-]*(?:password|passwd|pwd|secret|token|api[_-]?key|apikey|credential|signature|sig))=)[^&#\\s]*");
    private static final Set<String> PUBLIC_AUTH_FIELDS = Set.of("type", "header", "tokenUrl", "scope", "clientId",
            "username", "in", "name");

    private DefinitionMasker() {
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> mask(JobDefinition definition) {
        Map<String, Object> raw = ConfigMapper.mapper().convertValue(definition, Map.class);
        raw.values().removeIf(java.util.Objects::isNull);
        return maskMap(raw, Mode.NORMAL);
    }

    /** Any settings object (a notification, say), turned into a map and masked like a definition. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> maskObject(Object settings) {
        if (settings == null) {
            return null;
        }
        Map<String, Object> raw = ConfigMapper.mapper().convertValue(settings, Map.class);
        raw.values().removeIf(java.util.Objects::isNull);
        return maskMap(raw, Mode.NORMAL);
    }

    /** A URL with its password and credential-like query parameters masked, for logs. */
    public static String maskUrl(String url) {
        return (String) maskValue(url, Mode.NORMAL);
    }

    private enum Mode { NORMAL, ALL_VALUES, AUTH }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> maskMap(Map<String, Object> map, Mode mode) {
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (isSecretRef(value)) {
                copy.put(key, value);
            } else if (value instanceof Map<?, ?> nested) {
                Mode inner = "headers".equalsIgnoreCase(key) ? Mode.ALL_VALUES
                        : "auth".equalsIgnoreCase(key) ? Mode.AUTH
                        : mode == Mode.ALL_VALUES || mode == Mode.AUTH ? mode : Mode.NORMAL;
                copy.put(key, maskMap((Map<String, Object>) nested, inner));
            } else if (shouldMask(key, mode)) {
                copy.put(key, value == null ? null : MASK);
            } else {
                copy.put(key, maskValue(value, mode));
            }
        });
        return copy;
    }

    private static boolean shouldMask(String key, Mode mode) {
        return switch (mode) {
            case ALL_VALUES -> true;
            case AUTH -> !PUBLIC_AUTH_FIELDS.contains(key);
            case NORMAL -> SENSITIVE_KEY.matcher(key).matches() && !URL_KEY.matcher(key).matches();
        };
    }

    @SuppressWarnings("unchecked")
    private static Object maskValue(Object value, Mode mode) {
        if (value instanceof String text) {
            String masked = URL_PASSWORD.matcher(text).replaceAll("$1" + MASK + "@");
            return QUERY_CREDENTIAL.matcher(masked).replaceAll("$1" + MASK);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            for (Object item : list) {
                copy.add(item instanceof Map<?, ?> map && !isSecretRef(item)
                        ? maskMap((Map<String, Object>) map, mode) : maskValue(item, mode));
            }
            return copy;
        }
        return value;
    }

    private static boolean isSecretRef(Object value) {
        return value instanceof Map<?, ?> map && map.size() == 1 && map.get("secret") instanceof String;
    }
}
