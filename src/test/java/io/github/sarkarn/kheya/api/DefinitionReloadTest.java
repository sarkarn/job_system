package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.DefinitionSnapshots;
import io.github.sarkarn.kheya.core.JobRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Definitions can be reloaded without a restart, all or nothing; each definition is stored once for audit. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DefinitionReloadTest {

    static final Path DIR;

    static {
        try {
            DIR = Files.createTempDirectory("job-defs");
            Files.createDirectories(DIR.resolve("jobs"));
            write("connections.json", """
                    {"crm": {"type": "postgres",
                             "config": {"jdbcUrl": "jdbc:postgresql://nowhere:5432/crm", "username": "u",
                                        "password": {"secret": "crm-pw"}}}}
                    """);
            write("job_types.json", """
                    {"POSTGRES_TO_POSTGRES": {"source": "postgres", "destination": "postgres"}}
                    """);
            write("templates.json", "{}\n");
            write("jobs/a.json", job("r5_a", "crm.a", ""));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static String job(String name, String table, String more) {
        return "{\"jobName\": \"" + name + "\",\n"
                + " \"source\": {\"connectionRef\": \"crm\", \"table\": \"" + table + "\", \"keyColumn\": \"id\"},\n"
                + " \"destination\": {\"connectionRef\": \"crm\", \"table\": \"dw.out\", \"keyColumns\": [\"id\"]}"
                + more + "}\n";
    }

    static void write(String file, String content) throws IOException {
        Files.writeString(DIR.resolve(file), content);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("kheya.definitions.location", () -> DIR.toUri().toString());
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JobRunner runner;
    @Autowired
    DefinitionSnapshots snapshots;

    @Test
    void reload_addsChangesAndRemovesJobs_andAnInvalidSetChangesNothing() throws Exception {
        String before = DefinitionSnapshots.hash(runner.jobFactory("r5_a").orElseThrow());

        write("jobs/a.json", job("r5_a", "crm.a_v2", ""));
        write("jobs/b.json", job("r5_b", "crm.b",
                ",\n \"schedule\": {\"cron\": \"0 0 3 * * *\", \"enabledEnvironments\": [\"prod\"]}"));
        mockMvc.perform(post("/api/v1/definitions/reload"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[0]").value("r5_b"))
                .andExpect(jsonPath("$.changed[0]").value("r5_a"))
                .andExpect(jsonPath("$.removed").isEmpty());
        mockMvc.perform(get("/api/v1/jobs/{code}", "r5_b"))
                .andExpect(jsonPath("$.schedule.cron").value("0 0 3 * * *"))
                .andExpect(jsonPath("$.definition.destination.connectionRef").value("crm"));
        assertThat(DefinitionSnapshots.hash(runner.jobFactory("r5_a").orElseThrow())).isNotEqualTo(before);

        // A broken file: 422 listing the problem, and the jobs in use stay as they were.
        write("jobs/c.json", "{\"jobName\": \"r5_c\", \"source\": {\"connectionRef\": \"nowhere\", \"table\": \"x\"},"
                + " \"destination\": {\"connectionRef\": \"crm\", \"table\": \"y\"}}");
        write("jobs/d.json", "{\"jobName\": \"r5_d\", \"factory\": \"nope\"}");
        Files.delete(DIR.resolve("jobs/b.json"));
        mockMvc.perform(post("/api/v1/definitions/reload"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.problems", hasItem(containsString("r5_c"))))
                .andExpect(jsonPath("$.problems", hasItem(
                        "jobs/d.json (job 'r5_d'): factory: no TaskFactory bean named 'nope' (available: [helloJobFactory])")));
        assertThat(runner.jobFactory("r5_b")).isPresent();
        assertThat(runner.jobFactory("r5_c")).isEmpty();

        Files.delete(DIR.resolve("jobs/c.json"));
        Files.delete(DIR.resolve("jobs/d.json"));
        mockMvc.perform(post("/api/v1/definitions/reload"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.removed[0]").value("r5_b"));
        assertThat(runner.jobFactory("r5_b")).isEmpty();
        mockMvc.perform(post("/api/v1/jobs/{code}/runs", "r5_b")).andExpect(status().isNotFound());
    }

    @Test
    void aDefinitionIsStoredOnce_withCredentialsMasked() {
        var job = runner.jobFactory("r5_a").orElseThrow();
        String hash = snapshots.record(job);

        assertThat(snapshots.record(job)).isEqualTo(hash).hasSize(64);
        assertThat(snapshots.find(hash)).hasValueSatisfying(definition ->
                assertThat(definition).containsEntry("jobName", "r5_a").containsKey("source"));
        assertThat(snapshots.find("0".repeat(64))).isEmpty();
    }
}
