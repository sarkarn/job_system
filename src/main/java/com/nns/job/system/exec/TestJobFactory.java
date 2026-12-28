package com.nns.job.system.exec;

import com.nns.job.system.core.JobInstancePreExecuteCallback;
import com.nns.job.system.core.Task;
import com.nns.job.system.core.TaskFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Sample Java job: ten tasks that each log a line. Defined in job-definitions/jobs/test_job.json;
 * run it with POST /api/jobs/TestJob/runs.
 */
@Component
public class TestJobFactory implements TaskFactory {

    public static final String JOB_NAME = "TestJob";

    @Override
    public JobInstancePreExecuteCallback preExecuteCallback() {
        return new TestJobInstancePreExecuteCallback();
    }

    @Override
    public List<Task> createTasks() {
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(new TestTask());
        }
        return tasks;
    }
}
