package io.github.sarkarn.kheya.service;

import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import io.github.sarkarn.kheya.db.repository.JobTaskInstanceRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class JobTaskInstanceServiceImpl implements JobTaskInstanceService {

    private final JobTaskInstanceRepository jobTaskInstanceRepository;
    private final JdbcTemplate jdbc;

    public JobTaskInstanceServiceImpl(JobTaskInstanceRepository jobTaskInstanceRepository, JdbcTemplate jdbc) {
        this.jobTaskInstanceRepository = jobTaskInstanceRepository;
        this.jdbc = jdbc;
    }

    @Override
    public JobTaskInstance createJobTaskInstance(JobTaskInstance jobTaskInstance) {
        return jobTaskInstanceRepository.save(jobTaskInstance);
    }

    @Override
    public JobTaskInstance updateJobTaskInstance(JobTaskInstance jobTaskInstance) {
        return jobTaskInstanceRepository.save(jobTaskInstance);
    }

    @Override
    public void saveProgress(JobTaskInstance task) {
        jdbc.update("UPDATE job_task_instance SET progress = ?, progress_message = ? WHERE id = ?",
                task.getProgress(), task.getProgressMessage(), task.getId());
    }

    @Override
    public List<JobTaskInstance> findByJobInstanceId(Long jobInstanceId) {
        return jobTaskInstanceRepository.findByJobInstanceId(jobInstanceId);
    }

}
