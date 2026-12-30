package io.github.sarkarn.kheya.util;

import java.util.Collection;
import java.util.Map;

/** Describes record values in messages without showing them: values may be personal data. */
public final class Values {

    private Values() {
    }

    /** The value's kind and size, e.g. "text (12 chars)", never its content. */
    public static String describe(Object value) {
        return switch (value) {
            case null -> "null";
            case String s -> "text (" + s.length() + (s.length() == 1 ? " char)" : " chars)");
            case Number n -> "a number";
            case Boolean b -> "a boolean";
            case Map<?, ?> m -> "an object (" + m.size() + (m.size() == 1 ? " field)" : " fields)");
            case Collection<?> c -> "a list (" + c.size() + (c.size() == 1 ? " item)" : " items)");
            default -> "a " + value.getClass().getSimpleName();
        };
    }
}
