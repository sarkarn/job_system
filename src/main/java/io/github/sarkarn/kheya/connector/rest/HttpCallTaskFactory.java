package io.github.sarkarn.kheya.connector.rest;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.TaskFactory;
import io.github.sarkarn.kheya.core.breaker.CircuitBreakers;
import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiter;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiterRegistry;
import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.definition.CallDefinition;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.definition.ConnectionDefinition;
import io.github.sarkarn.kheya.definition.ParamTemplates;
import io.github.sarkarn.kheya.definition.Performance;
import io.github.sarkarn.kheya.secret.SecretResolver;
import lombok.extern.slf4j.Slf4j;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The task of an HTTP call job ({@code "call"} in its definition): one request to a
 * {@code rest_api} connection, with the connection's base URL, headers and authentication, the
 * job's rate limit, the connection's circuit breaker, and retries as the job's {@code performance}
 * says. The run's outputs are {@code statusCode} and {@code durationMs}.
 *
 * <p>An answer with a status the call does not expect fails the run, naming the status, the method
 * and the path as written in the definition: neither the response body nor the parameter values
 * are quoted.
 */
@Slf4j
public final class HttpCallTaskFactory implements TaskFactory {

    private final String jobName;
    private final ConnectionDefinition connection;
    private final CallDefinition call;
    private final Performance performance;
    private final SecretResolver secrets;
    private final RateLimiterRegistry rateLimiters;
    private final CircuitBreakers breakers;

    public HttpCallTaskFactory(String jobName, ConnectionDefinition connection, CallDefinition call,
                               Performance performance, SecretResolver secrets, RateLimiterRegistry rateLimiters,
                               CircuitBreakers breakers) {
        this.jobName = jobName;
        this.connection = connection;
        this.call = call;
        this.performance = performance;
        this.secrets = secrets;
        this.rateLimiters = rateLimiters;
        this.breakers = breakers;
    }

    @Override
    public List<Task> createTasks() {
        return createTasks(new RunContext(null, jobName, RunOptions.NONE));
    }

    @Override
    public List<Task> createTasks(RunContext run) {
        return List.of(new CallTask(run));
    }

    /** Parameters are the only option: no dry run, watermark, resume or replay. */
    @Override
    public void checkOptions(String jobName, RunOptions options) {
        if (!options.isDefault()) {
            throw new InvalidRunRequestException("Job '" + jobName + "' makes an HTTP call: it takes parameters,"
                    + " but no dry run, watermark, resume or replay");
        }
    }

    @Override
    public RetryPolicy retryPolicy() {
        return performance.retryPolicy();
    }

    /** "POST /days/{{param.asOf}}/close": the request as written, for messages. */
    private String written() {
        return call.method() + " " + call.path();
    }

    private final class CallTask extends Task {

        private final RunContext run;

        CallTask(RunContext run) {
            super(null);
            this.run = run;
        }

        @Override
        @SuppressWarnings("unchecked")
        public JobTaskResult execute() throws Exception {
            Map<String, Object> parts = ParamTemplates.apply(RestApiSourceConnector.TYPE, call.templated(), run.parameters());
            RestConnectionConfig config;
            try {
                config = ConfigMapper.convert(secrets.resolve(connection.config()), RestConnectionConfig.class);
            } catch (IllegalArgumentException ex) {
                throw new NonRetryableException("Connection '" + connection.name() + "': " + ex.getMessage(), ex);
            }
            RateLimiter limiter = performance.rateLimitPerMinute() == null ? null
                    : rateLimiters.forKey(connection.name(), performance.rateLimitPerMinute());
            CircuitBreaker breaker = breakers.forConnection(connection.name(), connection.circuitBreaker());

            Map<String, String> headers = new LinkedHashMap<>();
            ((Map<String, Object>) parts.get("headers")).forEach((name, value) -> headers.put(name, String.valueOf(value)));
            Object body = parts.get("body");
            HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(ConfigMapper.mapper().writeValueAsString(body));
            if (body != null) {
                headers.putIfAbsent("Content-Type", "application/json");
            }

            if (limiter != null) {
                limiter.acquire();
            }
            try (RestClient client = new RestClient(connection.name(), config)) {
                long started = System.nanoTime();
                HttpResponse<Void> response = CircuitBreakers.call(breaker, () -> {
                    HttpRequest request = client.request(client.uri((String) parts.get("path"),
                                    (Map<String, Object>) parts.get("params")), headers)
                            .method(call.method(), publisher)
                            .build();
                    // The body is never read: it is not needed, and so it can never be quoted.
                    HttpResponse<Void> answer = client.send(request, written(), HttpResponse.BodyHandlers.discarding());
                    // Recorded on every attempt, so a failed run shows what the last one got.
                    output("statusCode", answer.statusCode());
                    output("durationMs", (System.nanoTime() - started) / 1_000_000);
                    if (RestClient.isRetryable(answer.statusCode()) && !call.expects(answer.statusCode())) {
                        // Counts against the breaker, and is retried.
                        throw new RetryableException(client.describe() + ": " + written() + " returned HTTP "
                                + answer.statusCode(), null, RestClient.retryAfter(answer));
                    }
                    return answer;
                });
                long millis = (System.nanoTime() - started) / 1_000_000;
                int status = response.statusCode();
                if (status == 401 && client.retriesUnauthorized() && !call.expects(status)) {
                    throw new RetryableException(client.describe() + ": " + written() + " returned HTTP 401");
                }
                if (!call.expects(status)) {
                    throw new NonRetryableException(client.describe() + ": " + written() + " returned HTTP " + status
                            + " (expected " + (call.expectStatus().isEmpty() ? "2xx" : call.expectStatus()) + ")");
                }
                log.info("{}: {} returned HTTP {} in {} ms", jobName, written(), status, millis);
                progress(1.0, "HTTP " + status);
                return new JobTaskResult();
            }
        }
    }
}
