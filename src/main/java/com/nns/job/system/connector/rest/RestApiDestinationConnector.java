package com.nns.job.system.connector.rest;

import com.nns.job.system.connector.DestinationConnector;
import com.nns.job.system.connector.DestinationWriter;
import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.definition.ConfigMapper;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Writes rows to a JSON REST API. Connection type {@code rest_api}; see {@link RestDestinationOptions}. */
@Component
public class RestApiDestinationConnector implements DestinationConnector<RestDestinationOptions> {

    @Override
    public String type() {
        return RestApiSourceConnector.TYPE;
    }

    @Override
    public RestDestinationOptions parseOptions(Map<String, Object> options) {
        return ConfigMapper.convert(options, RestDestinationOptions.class);
    }

    @Override
    public DestinationWriter open(String connectionName, Map<String, Object> config, RestDestinationOptions options) {
        RestConnectionConfig connection;
        try {
            connection = ConfigMapper.convert(config, RestConnectionConfig.class);
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableException("Connection '" + connectionName + "': " + ex.getMessage(), ex);
        }
        return new RestApiWriter(connectionName, connection, options);
    }
}
