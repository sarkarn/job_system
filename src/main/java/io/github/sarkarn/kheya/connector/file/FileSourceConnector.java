package io.github.sarkarn.kheya.connector.file;

import io.github.sarkarn.kheya.connector.SourceConnector;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.connector.Watermark;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Reads CSV or Excel files from a folder. Connection type {@code file}; see
 * {@link FileConnectionConfig} and {@link FileSourceOptions}. No matching file means no records.
 */
@Component
public class FileSourceConnector implements SourceConnector<FileSourceOptions> {

    public static final String TYPE = "file";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public FileSourceOptions parseOptions(Map<String, Object> options) {
        return ConfigMapper.convert(options, FileSourceOptions.class);
    }

    @Override
    public SourceReader open(String connectionName, Map<String, Object> config, FileSourceOptions options,
                             Watermark watermark) {
        FileConnectionConfig connection;
        try {
            connection = ConfigMapper.convert(config, FileConnectionConfig.class);
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableException("Connection '" + connectionName + "': " + ex.getMessage(), ex);
        }
        Path directory = Path.of(connection.directory()).toAbsolutePath().normalize();
        if (!Files.isDirectory(directory)) {
            // A share that is not mounted yet is worth another try.
            throw new RetryableException("Connection '" + connectionName + "': folder " + directory + " is not there");
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> matching = Files.newDirectoryStream(directory, options.path())) {
            for (Path file : matching) {
                if (Files.isRegularFile(file) && file.toAbsolutePath().normalize().getParent().equals(directory)) {
                    files.add(file);
                }
            }
        } catch (IOException ex) {
            throw new RetryableException("Connection '" + connectionName + "': cannot list " + directory + ": " + ex, ex);
        }
        files.sort(Comparator.comparing(file -> file.getFileName().toString()));
        return new FileReader(files, options, watermark);
    }
}
