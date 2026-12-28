package com.nns.job.system.core;

import com.nns.job.system.config.JobSystemProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The runs in progress in this application node. A run is added in the transaction that creates
 * it, before it commits, and removed once its end is committed. So a RUNNING row of this node
 * that is not here belongs to an earlier life of the node, which stopped.
 */
@Component
public class ActiveRuns {

    private final Map<Long, RunControl> runs = new ConcurrentHashMap<>();
    private final String nodeId;

    /** For tests: a node called "local". */
    public ActiveRuns() {
        this("local");
    }

    public ActiveRuns(String nodeId) {
        this.nodeId = nodeId;
    }

    @Autowired
    public ActiveRuns(JobSystemProperties properties, @Value("${server.port:8080}") String port) {
        this(nodeId(properties.runs().nodeId(), port));
    }

    private static String nodeId(String configured, String port) {
        if (configured != null && !configured.isBlank()) {
            return configured.strip();
        }
        try {
            return InetAddress.getLocalHost().getHostName() + ":" + port;
        } catch (UnknownHostException ex) {
            throw new IllegalStateException("Cannot name this node from its host name; set job-system.runs.node-id", ex);
        }
    }

    /** This application node's name, stored on the runs it starts. */
    public String nodeId() {
        return nodeId;
    }

    void add(RunControl run) {
        runs.put(run.runId(), run);
    }

    void remove(Long runId) {
        runs.remove(runId);
    }

    public Optional<RunControl> get(Long runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    public boolean contains(Long runId) {
        return runs.containsKey(runId);
    }

    public Collection<RunControl> all() {
        return runs.values();
    }

    public int size() {
        return runs.size();
    }
}
