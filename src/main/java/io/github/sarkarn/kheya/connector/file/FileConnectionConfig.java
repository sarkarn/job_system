package io.github.sarkarn.kheya.connector.file;

/**
 * The {@code config} of a {@code file} connection: the one folder its jobs read from.
 *
 * <pre>
 * drops:
 *   type: file
 *   config: {directory: /data/incoming}
 * </pre>
 */
record FileConnectionConfig(String directory) {

    FileConnectionConfig {
        if (directory == null || directory.isBlank()) {
            throw new IllegalArgumentException("directory is required");
        }
    }
}
