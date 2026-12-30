package io.github.sarkarn.kheya.notify;

import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AlertGateTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AlertGate gate = new AlertGate(jdbc);

    private static JobInstance run(RunStatus status) {
        JobInstance run = new JobInstance();
        run.setId(7L);
        run.setStatus(status);
        return run;
    }

    @Test
    void aFailureNoChannelTakes_sendsNothing_andDoesNotStartTheQuietTime() {
        NotificationSettings failedOnly = new NotificationSettings(List.of("FAILED"), List.of("owners@example.com"),
                null, null, 1, "PT6H");

        assertThat(gate.decide("load", failedOnly, run(RunStatus.PARTIAL))).isEqualTo(new AlertGate.Decision(false, false));
        verifyNoInteractions(jdbc);
    }

    @Test
    void dryRunsAndJobsWithoutNotifications_areLeftAlone() {
        JobInstance dry = run(RunStatus.FAILED);
        dry.setDryRun(true);
        NotificationSettings settings = new NotificationSettings(null, List.of("owners@example.com"), null);

        assertThat(gate.decide("load", settings, dry)).isEqualTo(new AlertGate.Decision(false, false));
        assertThat(gate.decide("load", null, run(RunStatus.FAILED))).isEqualTo(new AlertGate.Decision(false, false));
        verifyNoInteractions(jdbc);
    }

    @Test
    void recovered_goesToChannelsThatListIt_orThatGetFailures_whenThresholdsAreSet() {
        NotificationSettings plain = new NotificationSettings(null, List.of("owners@example.com"), null);
        NotificationSettings throttled = new NotificationSettings(null, List.of("owners@example.com"), null, null, 3, null);
        NotificationSettings listed = new NotificationSettings(List.of("FAILED", "RECOVERED"),
                List.of("owners@example.com"), null);

        assertThat(plain.emailsRecovered()).as("the defaults send what they sent before").isFalse();
        assertThat(throttled.emailsRecovered()).isTrue();
        assertThat(listed.emailsRecovered()).isTrue();
    }
}
