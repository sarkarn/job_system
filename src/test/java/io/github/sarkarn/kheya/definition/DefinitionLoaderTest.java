package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.connector.ConnectorRegistry;
import io.github.sarkarn.kheya.connector.jdbc.DataSourceRegistry;
import io.github.sarkarn.kheya.connector.jdbc.PostgresDestinationConnector;
import io.github.sarkarn.kheya.connector.jdbc.PostgresSourceConnector;
import io.github.sarkarn.kheya.connector.rest.RestApiSourceConnector;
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
        return loadAll(folder, environment).pipelineJobs();
    }

    private DefinitionLoader.Loaded loadAll(String folder, String environment) {
        return new DefinitionLoader(new PathMatchingResourcePatternResolver(), "classpath:definitions/" + folder + "/",
                environment, properties, connectors).load();
    }

    private static ResolvedJob job(List<ResolvedJob> jobs, String code) {
        return jobs.stream().filter(j -> j.jobName().equals(code)).findFirst().orElseThrow();
    }

    @Test
    void loadsEveryJob_withItsJobTypeAndDefaultTemplate() {
        List<ResolvedJob> jobs = load("valid", "local");

        assertThat(jobs).extracting(ResolvedJob::jobName).containsExactly("customers", "orders");
        ResolvedJob customers = job(jobs, "customers");
        assertThat(customers.jobType()).isEqualTo("REST_API_TO_POSTGRES");
        assertThat(customers.file()).isEqualTo("jobs/customers.json");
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
                .isEqualTo(new io.github.sarkarn.kheya.core.breaker.CircuitBreakerOverride(null, 80, null, null, 120));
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
                        p -> assertThat(p).startsWith("jobs/a_bad_paging.json (job 'bad_paging'): source: pagination")
                                .contains("pagination.type must be none, page_number or next_link; was 'cursor'"),
                        p -> assertThat(p).startsWith("jobs/b_typo.json (job 'typo'): performance")
                                .contains("pageSzie"),
                        p -> assertThat(p).startsWith("jobs/c_unknown_connection.json (job 'unknown_connection'): ")
                                .contains("source.connectionRef: unknown connection 'nope'"),
                        p -> assertThat(p).startsWith("jobs/d_duplicate_2.json (job 'twice'): ")
                                .contains("also used by jobs/d_duplicate_1.json"),
                        p -> assertThat(p).startsWith("jobs/e_missing_placeholder.json (job 'missing_placeholder'): source.path")
                                .contains("orders.path"),
                        p -> assertThat(p).startsWith("jobs/f_bad_table.json (job 'bad_table'): destination: ")
                                .contains("not a valid SQL name"),
                        p -> assertThat(p).startsWith("jobs/g_watermark_without_incremental.json (job 'watermark_without_incremental'): ")
                                .contains("{{watermark}} is used but the job has no incremental section"),
                        p -> assertThat(p).startsWith("jobs/h_bad_initial.json (job 'bad_initial'): ")
                                .contains("incremental.initial 'last tuesday' is not a valid timestamp"),
                        p -> assertThat(p).startsWith("jobs/i_bad_strategy.json (job 'bad_strategy'): ")
                                .contains("errorHandling.strategy must be continue_on_error or fail_fast"),
                        p -> assertThat(p).startsWith("jobs/j_incremental_column.json (job 'incremental_not_a_column'): ")
                                .contains("incremental.field: columns must include incremental.field 'updated_at'"),
                        p -> assertThat(p).startsWith("jobs/k_rest_incremental_without_watermark.json (job 'rest_incremental_without_watermark'): ")
                                .contains("incremental.field: the job is incremental, so put {{watermark}} in source params")));
    }

    @Test
    void jobFilesAndConnections_areAllAJobNeeds() {
        ResolvedJob customers = job(load("minimal", "local"), "customers");

        assertThat(customers.jobType()).isEqualTo("REST_API_TO_POSTGRES");
        assertThatThrownBy(() -> load("minimal_invalid", "local"))
                .isInstanceOf(DefinitionException.class)
                .satisfies(ex -> assertThat(((DefinitionException) ex).problems()).singleElement().asString()
                        .contains("source.connectionRef: unknown connection 'shop_api'"
                                + " (there is no connections.json, or it defines none)"));
    }

    @Test
    void missingFolder_meansNoJobs() {
        assertThat(load("does-not-exist", "local")).isEmpty();
    }

    @Test
    void javaJobs_areDefinedByTheirFile_severalToAFile_withEnvironmentOverrides() {
        List<DefinitionLoader.JavaJob> local = loadAll("java", "local").javaJobs();

        assertThat(local).extracting(job -> job.definition().jobName()).containsExactly("nightly_export", "paused");
        JavaJobDefinition nightly = local.getFirst().definition();
        assertThat(nightly.factory()).isEqualTo("exportTasks");
        assertThat(nightly.description()).isEqualTo("Exports yesterday's orders");
        assertThat(nightly.enabled()).isTrue();
        assertThat(nightly.schedule().enabledIn("dev")).isTrue();
        assertThat(nightly.notification().to()).containsExactly("owners@example.com");
        assertThat(local.getFirst().file()).isEqualTo("jobs/java_jobs.json");
        assertThat(local.get(1).definition().schedule().enabledIn("dev")).as("schedule.enabled: false").isFalse();

        assertThat(loadAll("java", "dev").javaJobs().getFirst().definition().enabled()).isFalse();
    }

    @Test
    void badJsonFiles_areReported() {
        assertThatThrownBy(() -> loadAll("java_invalid", "local"))
                .isInstanceOfSatisfying(DefinitionException.class, ex -> assertThat(ex.problems()).satisfiesExactly(
                        p -> assertThat(p).startsWith("jobs/a_duplicate_key.json: cannot read: ").contains("factory"),
                        p -> assertThat(p).startsWith("jobs/b_nothing.json (job 'no_factory_or_source'): ")
                                .contains("source is required"),
                        p -> assertThat(p).isEqualTo("jobs/c_jobs_and_more.json: a file of several jobs holds only"
                                + " {\"jobs\": [...]}")));
    }

    @Test
    void chainsAndRunControl_areChecked_unknownJobsAndLoopsIncluded() {
        assertThatThrownBy(() -> loadAll("chains_invalid", "local"))
                .isInstanceOfSatisfying(DefinitionException.class, ex -> assertThat(ex.problems()).satisfiesExactlyInAnyOrder(
                        p -> assertThat(p).startsWith("jobs/jobs.json (job 'BadOverlap'): ")
                                .contains("onOverlap must be \"skip\" or \"queue\", was \"sometimes\""),
                        p -> assertThat(p).startsWith("jobs/jobs.json (job 'LimitWithoutQueue'): ")
                                .contains("queueLimit is only used with \"onOverlap\": \"queue\""),
                        p -> assertThat(p).startsWith("jobs/jobs.json (job 'ZeroTimeout'): ")
                                .contains("timeoutMinutes must be at least 1, was 0"),
                        p -> assertThat(p).isEqualTo("jobs/jobs.json (job 'C'): onPartial: unknown job 'Missing'"),
                        p -> assertThat(p).isEqualTo("jobs/jobs.json (job 'A'): chains form a loop: A -> B -> C -> A"
                                + " (a job may not start itself, directly or through other jobs)"),
                        p -> assertThat(p).isEqualTo("jobs/jobs.json (job 'Self'): chains form a loop: Self -> Self"
                                + " (a job may not start itself, directly or through other jobs)")));
    }

    @Test
    void groupsAndParameters_load_withEnvironmentOverridesOfGroups() {
        DefinitionLoader.Loaded loaded = loadAll("groups_params", "local");

        assertThat(loaded.groups()).containsOnlyKeys("finance", "ops");
        assertThat(loaded.groups().get("finance").maxConcurrent()).isEqualTo(2);
        assertThat(loaded.groups().get("finance").enabled()).isTrue();
        assertThat(loaded.groups().get("finance").notification().to()).containsExactly("finance-data@example.com");
        assertThat(loaded.groups().get("ops").cap()).isZero();
        assertThat(loadAll("groups_params", "dev").groups().get("finance").enabled()).isFalse();

        JavaJobDefinition report = loaded.javaJobs().stream().map(DefinitionLoader.JavaJob::definition)
                .filter(job -> job.jobName().equals("Report")).findFirst().orElseThrow();
        assertThat(report.group()).isEqualTo("finance");
        assertThat(report.jobParameters().resolve(null)).containsEntry("region", "EU");
        assertThat(report.runPolicy().onSuccess()).singleElement().satisfies(target -> {
            assertThat(target.job()).isEqualTo("Marts");
            assertThat(target.parametersFor(java.util.Map.of("region", "US")))
                    .containsEntry("region", "US").containsEntry("asOf", "2026-01-31");
        });
        assertThat(job(loaded.pipelineJobs(), "orders").definition().group()).isEqualTo("ops");
    }

    @Test
    void groupsAndParameters_areChecked() {
        assertThatThrownBy(() -> loadAll("groups_params_invalid", "local"))
                .isInstanceOfSatisfying(DefinitionException.class, ex -> assertThat(ex.problems()).satisfiesExactlyInAnyOrder(
                        p -> assertThat(p).isEqualTo("groups.json (group 'bad'): maxConcurrent must be at least 1, was 0"),
                        p -> assertThat(p).startsWith("jobs/jobs.json (job 'UnknownGroup'): group: unknown group 'nope'"),
                        p -> assertThat(p).startsWith("jobs/jobs.json (job 'ScheduledWithRequired'): ")
                                .contains("a job with required parameters [asOf] cannot have a schedule"),
                        p -> assertThat(p).isEqualTo("jobs/jobs.json (job 'ChainMissing'): onSuccess: job 'Needs'"
                                + " requires parameter(s) [asOf]"),
                        p -> assertThat(p).isEqualTo("jobs/jobs.json (job 'ChainUnknown'): onSuccess: job 'Needs'"
                                + " takes no parameter(s) [colour]"),
                        p -> assertThat(p).isEqualTo("jobs/jobs.json (job 'ChainUndeclared'): onSuccess: job 'Needs'"
                                + " is passed {{param.x}} of parameter(s) [day] that this job does not declare"),
                        p -> assertThat(p).startsWith("jobs/jobs.json (job 'BadParam'): ").contains("parameters.x: ")
                                .contains("type must be one of"),
                        p -> assertThat(p).isEqualTo("jobs/jobs.json (job 'ParamInTable'): destination.table:"
                                + " {{param.x}} is not allowed here (a postgres connection takes none)")));
    }

    @Test
    void callAndSqlJobs_loadWithTheirConnection_andFixedDelayAndAlertSettings() {
        DefinitionLoader.Loaded loaded = loadAll("phase9", "local");

        assertThat(loaded.pipelineJobs()).isEmpty();
        DefinitionLoader.JavaJob close = loaded.javaJobs().getFirst();
        assertThat(close.definition().kind()).isEqualTo(JavaJobDefinition.HTTP_CALL);
        assertThat(close.connection().name()).isEqualTo("shop_api");
        assertThat(close.definition().call().method()).isEqualTo("POST");
        assertThat(close.definition().call().expects(202)).isTrue();
        assertThat(close.definition().call().expects(204)).isFalse();
        assertThat(close.definition().performance().maxAttempts()).isEqualTo(2);
        assertThat(close.definition().schedule().delay()).isEqualTo(java.time.Duration.ofMinutes(10));
        assertThat(close.definition().notification().alertAfter()).isEqualTo(3);
        assertThat(close.definition().notification().throttles()).isTrue();

        DefinitionLoader.JavaJob refresh = loaded.javaJobs().get(1);
        assertThat(refresh.definition().kind()).isEqualTo(JavaJobDefinition.SQL);
        assertThat(refresh.connection().type()).isEqualTo("postgres");
        // The cast stays, the comment is left alone, :asOf becomes a bind value.
        assertThat(refresh.definition().sql().parsed().jdbc())
                .isEqualTo("CALL refresh_marts(?::date) -- :notAParameter");
        assertThat(refresh.definition().sql().parsed().names()).containsExactly("asOf");
        assertThat(refresh.definition().performance().maxAttempts()).as("default").isEqualTo(4);
    }

    @Test
    void badCallSqlScheduleAndAlertSettings_areReported() {
        assertThatThrownBy(() -> loadAll("phase9_invalid", "local"))
                .isInstanceOfSatisfying(DefinitionException.class, ex -> assertThat(ex.problems()).satisfiesExactlyInAnyOrder(
                        p -> assertThat(p).contains("'a_call_to_postgres'")
                                .contains("call.connection: connection 'warehouse' is of type 'postgres'"),
                        p -> assertThat(p).contains("'b_undeclared_sql_param'")
                                .contains(":name names undeclared parameter(s) [cutoff]"),
                        p -> assertThat(p).contains("'c_two_kinds'").contains("more than one of factory, call and sql"),
                        p -> assertThat(p).contains("'d_paging_on_call'").contains("[pageSize] apply only to pipeline jobs"),
                        p -> assertThat(p).contains("'e_template_in_sql'").contains("{{...}} is not allowed in SQL"),
                        p -> assertThat(p).contains("'f_fixed_delay_catch_up'").contains("not to fixedDelay"),
                        p -> assertThat(p).contains("'g_bad_alert_after'").contains("alertAfter must be at least 1"),
                        p -> assertThat(p).contains("'h_undeclared_path_param'")
                                .contains("call.path: {{param.x}} names undeclared parameter(s) [asOf]")));
    }
}
