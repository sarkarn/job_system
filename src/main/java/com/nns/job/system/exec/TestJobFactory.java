package com.nns.job.system.exec;

import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobInstancePreExecuteCallback;
import com.nns.job.system.core.Task;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** Sample job: ten tasks that each log a line. Run it with POST /api/jobs/TestJob/runs. */
@Component
public class TestJobFactory implements JobFactory {

    public static final String JOB_CODE = "TestJob";

    @Override
    public String jobCode() {
        return JOB_CODE;
    }

    @Override
    public String jobName() {
        return "Test Job";
    }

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
