package io.github.sarkarn.kheya.definition;

import java.util.List;

/** One or more job definitions are invalid. Thrown at startup, listing every problem found. */
public class DefinitionException extends RuntimeException {

    private final List<String> problems;

    public DefinitionException(List<String> problems) {
        super("Invalid job definitions:\n  - " + String.join("\n  - ", problems));
        this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
        return problems;
    }
}
