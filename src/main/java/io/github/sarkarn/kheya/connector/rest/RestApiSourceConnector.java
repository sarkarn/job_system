package io.github.sarkarn.kheya.connector.rest;

import io.github.sarkarn.kheya.connector.SourceConnector;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.connector.Watermark;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Reads records from a paginated JSON REST API. Connection type {@code rest_api}. */
@Component
public class RestApiSourceConnector implements SourceConnector<RestSourceOptions> {

    public static final String TYPE = "rest_api";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public RestSourceOptions parseOptions(Map<String, Object> options) {
        return ConfigMapper.convert(options, RestSourceOptions.class);
    }

    /** The watermark can only reach the API through {@code {{watermark}}} in params, headers or body. */
    @Override
    public void checkIncremental(RestSourceOptions options, String field) {
        if (!options.usesWatermark()) {
            throw new IllegalArgumentException("the job is incremental, so put " + RestSourceOptions.WATERMARK
                    + " in source params, headers or body (for example params: {updated_since: \""
                    + RestSourceOptions.WATERMARK + "\"}); otherwise every run reads everything");
        }
    }

    @Override
    public SourceReader open(String connectionName, Map<String, Object> config, RestSourceOptions options,
                             Watermark watermark) {
        RestConnectionConfig connection;
        try {
            connection = ConfigMapper.convert(config, RestConnectionConfig.class);
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableException("Connection '" + connectionName + "': " + ex.getMessage(), ex);
        }
        return new RestApiReader(connectionName, connection,
                watermark == null ? options : options.withWatermark(watermark.value()));
    }
}
