package io.github.sarkarn.kheya.core;

import java.util.List;

/**
 * Published after job definitions were reloaded and the new jobs are in use.
 *
 * @param added   codes of jobs that are new
 * @param removed codes of jobs that are gone; their runs in progress finish with the old definition
 * @param changed codes of jobs whose definition changed; runs started from now on use the new one
 */
public record JobsReloadedEvent(List<String> added, List<String> removed, List<String> changed) {
}
