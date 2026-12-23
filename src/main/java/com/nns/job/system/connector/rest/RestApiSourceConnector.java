package com.nns.job.system.connector.rest;

import com.nns.job.system.connector.SourceConnector;
import com.nns.job.system.connector.SourceReader;
import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.definition.ConfigMapper;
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

    @Override
    public SourceReader open(String connectionName, Map<String, Object> config, RestSourceOptions options) {
        RestConnectionConfig connection;
        try {
            connection = ConfigMapper.convert(config, RestConnectionConfig.class);
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableException("Connection '" + connectionName + "': " + ex.getMessage(), ex);
        }
        return new RestApiReader(connectionName, connection, options);
    }
}
