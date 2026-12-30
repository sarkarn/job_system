package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.ops.ClusterLocks;
import io.github.sarkarn.kheya.ops.StaleRunSweeper;
import io.github.sarkarn.kheya.service.JobInstanceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** Phase 6: the run-control fields of a definition, and per-job timeouts. */
class RunPolicyTest {

    @Test
    void theDefaults_skipOverlaps_chainNothing_andUseTheGlobalTimeout() {
        RunPolicy policy = RunPolicy.of(null, null, null, null, null, null);

        assertThat(policy).isEqualTo(RunPolicy.DEFAULT);
        assertThat(policy.timeout()).isNull();
        assertThat(policy.queueCapacity()).isZero();
        assertThat(policy.chainTargets()).isEmpty();
    }

    @Test
    void aQueueingJob_hasRoomForItsQueueLimit_andChainsByStatus() {
        RunPolicy policy = RunPolicy.of(90, "QUEUE", 3, List.of("a"), List.of("b"), List.of("c", "a"));

        assertThat(policy.timeout()).isEqualTo(Duration.ofMinutes(90));
        assertThat(policy.queueCapacity()).isEqualTo(3);
        assertThat(policy.chainedOn(RunStatus.SUCCEEDED)).extracting(ChainTarget::job).containsExactly("a");
        assertThat(policy.chainedOn(RunStatus.PARTIAL)).extracting(ChainTarget::job).containsExactly("b");
        assertThat(policy.chainedOn(RunStatus.FAILED)).extracting(ChainTarget::job).containsExactly("c", "a");
        assertThat(policy.chainedOn(RunStatus.CANCELLED)).isEmpty();
        assertThat(policy.chainTargets()).containsExactly("a", "b", "c");
        assertThat(RunPolicy.of(null, "queue", null, null, null, null).queueCapacity()).isEqualTo(1);
    }

    @Test
    void mistakes_nameTheField() {
        assertThatThrownBy(() -> RunPolicy.of(null, null, null, List.of("a", "a"), null, null))
                .hasMessage("onSuccess names job 'a' twice");
        assertThatThrownBy(() -> RunPolicy.of(null, null, null, null, List.of(" "), null))
                .hasMessage("onPartial holds an empty job name");
        assertThatThrownBy(() -> RunPolicy.of(null, "queue", 0, null, null, null))
                .hasMessage("queueLimit must be at least 1, was 0");
    }

    @Test
    void theSweeper_usesAJobsOwnTimeout_andTheGlobalOneForOtherJobs() {
        ActiveRuns activeRuns = new ActiveRuns();
        RunControl ownTimeout = new RunControl(1L, "Quick", Duration.ZERO);
        RunControl globalTimeout = new RunControl(2L, "Slow", null);
        activeRuns.add(ownTimeout);
        activeRuns.add(globalTimeout);
        KheyaProperties properties = io.github.sarkarn.kheya.TestProperties.with(Duration.ofHours(6),
                new KheyaProperties.Notification("kheya@localhost"));
        @SuppressWarnings("unchecked")
        ObjectProvider<JobRunner> noRunner = mock(ObjectProvider.class);
        StaleRunSweeper sweeper = new StaleRunSweeper(mock(JobInstanceService.class), activeRuns,
                mock(AbandonedRuns.class), mock(TaskScheduler.class), properties, ClusterLocks.local(), noRunner);

        assertThat(sweeper.sweep()).isEqualTo(1);

        assertThat(ownTimeout.cancelReason()).isEqualTo("It ran longer than its job's timeoutMinutes (0)");
        assertThat(globalTimeout.isCancelled()).isFalse();
    }
}
