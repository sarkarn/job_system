package com.nns.job.system.definition;

import com.nns.job.system.connector.ConnectorRegistry;
import com.nns.job.system.connector.jdbc.DataSourceRegistry;
import com.nns.job.system.connector.jdbc.PostgresDestinationConnector;
import com.nns.job.system.connector.jdbc.PostgresSourceConnector;
import com.nns.job.system.connector.rest.RestApiSourceConnector;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefinitionLoaderTest {

    private final DataSourceRegistry dataSources = new DataSourceRegistry();
    private final ConnectorRegistry connectors = new ConnectorRegistry(
            List.of(new RestApiSourceConnector(), new PostgresSourceConnector(dataSources)),
            List.of(new PostgresDestinationConnector(dataSources)));
    private final MockEnvironment properties = new MockEnvironment()
            .withProperty("customers.api.url", "https://customers.example.com");

    private List<ResolvedJob> load(String folder, String environment) {
        return new DefinitionLoader(new PathMatchingResourcePatternResolver(), "classpath:definitions/" + folder + "/",
                environment, properties, connectors).load();
    }

    private static ResolvedJob job(List<ResolvedJob> jobs, String code) {
        return jobs.stream().filter(j -> j.jobCode().equals(code)).findFirst().orElseThrow();
    }

    @Test
    void loadsEveryJob_withItsJobTypeAndDefaultTemplate() {
        List<ResolvedJob> jobs = load("valid", "local");

        assertThat(jobs).extracting(ResolvedJob::jobCode).containsExactly("customers", "orders");
        ResolvedJob customers = job(jobs, "customers");
        assertThat(customers.jobType()).isEqualTo("REST_API_TO_POSTGRES");
        assertThat(customers.file()).isEqualTo("jobs/customers.yml");
        // From the job type's default template:
        assertThat(customers.definition().performance().maxAttempts()).isEqualTo(4);
        assertThat(customers.definition().performance().rateLimitPerMinute()).isEqualTo(600);
        assertThat(customers.definition().performance().pageSize()).isEqualTo(500);
        assertThat(customers.definition().transform().required()).containsExactly("customer_id", "email");
        assertThat(customers.source().connection().name()).isEqualTo("customers_api");
        assertThat(customers.destination().connection().type()).isEqualTo("postgres");
    }

    @Test
    void ownTemplates_replaceTheJobTypesDefault() {
        ResolvedJob orders = job(load("valid", "local"), "orders");

        assertThat(orders.jobType()).isEqualTo("REST_API_TO_POSTGRES");
        assertThat(orders.definition().performance().maxAttempts()).isEqualTo(1); // from "strict"
        assertThat(orders.definition().performance().rateLimitPerMinute()).isNull(); // default template not applied
    }

    @Test
    void environmentOverrides_applyToJobsAndConnections() {
        List<ResolvedJob> dev = load("valid", "dev");

        assertThat(job(dev, "customers").definition().performance().pageSize()).isEqualTo(100);
        assertThat(job(dev, "customers").definition().performance().maxAttempts()).isEqualTo(4); // template kept
        assertThat(job(dev, "orders").source().connection().config()).containsEntry("baseUrl", "https://orders-dev.example.com");
    }

    @Test
    void aConnection_mayHaveItsOwnCircuitBreakerSettings() {
        List<ResolvedJob> jobs = load("valid", "local");

        assertThat(job(jobs, "orders").source().connection().circuitBreaker())
                .isEqualTo(new com.nns.job.system.core.breaker.CircuitBreakerOverride(null, 80, null, null, 120));
        assertThat(job(jobs, "customers").source().connection().circuitBreaker()).isNull();
    }

    @Test
    void placeholdersAreResolved_butSecretsStayReferences() {
        ResolvedJob customers = job(load("valid", "local"), "customers");

        Map<String, Object> config = customers.source().connection().config();
        assertThat(config).containsEntry("baseUrl", "https://customers.example.com");
        assertThat(config.get("auth")).isEqualTo(Map.of("type", "api_key", "header", "x-api-key",
                "value", Map.of("secret", "customers-api-key")));
    }

    @Test
    void invalidDefinitions_areAllReported_withFileJobAndField() {
        assertThatThrownBy(() -> load("invalid", "local"))
                .isInstanceOfSatisfying(DefinitionException.class, ex -> assertThat(ex.problems()).satisfiesExactlyInAnyOrder(
                        p -> assertThat(p).startsWith("jobs/a_bad_paging.yml (job 'bad_paging'): source: pagination")
                                .contains("pagination.type must be none, page_number or next_link; was 'cursor'"),
                        p -> assertThat(p).startsWith("jobs/b_typo.yml (job 'typo'): performance")
                                .contains("pageSzie"),
                        p -> assertThat(p).startsWith("jobs/c_unknown_connection.yml (job 'unknown_connection'): ")
                                .contains("source.connectionRef: unknown connection 'nope'"),
                        p -> assertThat(p).startsWith("jobs/d_duplicate_2.yml (job 'twice'): ")
                                .contains("also used by jobs/d_duplicate_1.yml"),
                        p -> assertThat(p).startsWith("jobs/e_missing_placeholder.yml (job 'missing_placeholder'): source.path")
                                .contains("orders.path"),
                        p -> assertThat(p).startsWith("jobs/f_bad_table.yml (job 'bad_table'): destination: ")
                                .contains("not a valid SQL name"),
                        p -> assertThat(p).startsWith("jobs/g_watermark_without_incremental.yml (job 'watermark_without_incremental'): ")
                                .contains("{{watermark}} is used but the job has no incremental section"),
                        p -> assertThat(p).startsWith("jobs/h_bad_initial.yml (job 'bad_initial'): ")
                                .contains("incremental.initial 'last tuesday' is not a valid timestamp"),
                        p -> assertThat(p).startsWith("jobs/i_bad_strategy.yml (job 'bad_strategy'): ")
                                .contains("errorHandling.strategy must be continue_on_error or fail_fast"),
                        p -> assertThat(p).startsWith("jobs/j_incremental_column.yml (job 'incremental_not_a_column'): ")
                                .contains("incremental.field: columns must include incremental.field 'updated_at'"),
                        p -> assertThat(p).startsWith("jobs/k_rest_incremental_without_watermark.yml (job 'rest_incremental_without_watermark'): ")
                                .contains("incremental.field: the job is incremental, so put {{watermark}} in source params")));
    }

    @Test
    void missingFolder_meansNoJobs() {
        assertThat(load("does-not-exist", "local")).isEmpty();
    }
}
