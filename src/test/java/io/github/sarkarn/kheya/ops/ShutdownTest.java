package io.github.sarkarn.kheya.ops;

import io.github.sarkarn.kheya.KheyaApplication;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.RunTrigger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stopping the application cancels the runs in progress, and they still save their end: the
 * run pools stop before the database beans they use are closed.
 */
class ShutdownTest {

    private static final String DB = "jdbc:h2:mem:kheya;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
            + "DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";

    @AfterEach
    void release() {
        OperationsTest.BlockingJob.release.countDown();
    }

    @Test
    void stoppingTheApplication_cancelsTheRunsInProgress_andRecordsThem() throws Exception {
        OperationsTest.BlockingJob.started = new CountDownLatch(1);
        OperationsTest.BlockingJob.release = new CountDownLatch(1);
        ConfigurableApplicationContext context = new SpringApplicationBuilder(KheyaApplication.class,
                OperationsTest.Jobs.class)
                .profiles("test")
                .properties("server.port=0")
                .run("--kheya.definitions.location=classpath:ops-test-definitions/");
        Long runId;
        try {
            runId = context.getBean(JobRunner.class)
                    .start(OperationsTest.BlockingJob.JOB_NAME, RunTrigger.MANUAL, RunOptions.NONE).runId();
            assertThat(OperationsTest.BlockingJob.started.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            context.close();
        }

        try (Connection db = DriverManager.getConnection(DB, "sa", "");
             PreparedStatement run = db.prepareStatement(
                     "SELECT ji.status, ji.failure_reason, l.run_id AS claim, t.status AS task_status"
                             + " FROM job_instance ji LEFT JOIN job_lock l ON l.job_name = ji.job_name"
                             + " JOIN job_task_instance t ON t.job_instance_id = ji.id WHERE ji.id = ?")) {
            run.setLong(1, runId);
            try (ResultSet rs = run.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("status")).isEqualTo("CANCELLED");
                assertThat(rs.getString("failure_reason")).isEqualTo("Cancelled: The application is shutting down");
                assertThat(rs.getObject("claim")).isNull();
                assertThat(rs.getString("task_status")).isEqualTo("CANCELLED");
            }
        }
    }
}
