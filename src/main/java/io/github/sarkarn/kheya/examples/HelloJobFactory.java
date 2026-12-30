package io.github.sarkarn.kheya.examples;

import io.github.sarkarn.kheya.core.JobInstancePreExecuteCallback;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.TaskFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Sample Java job: ten tasks that each log a line. A Java job is a {@link TaskFactory} bean that a
 * definition file names ({@code job-definitions/jobs/hello_job.json}); a bean no file names never
 * runs. Start it with {@code POST /api/v1/jobs/HelloJob/runs}.
 */
@Component
public class HelloJobFactory implements TaskFactory {

    public static final String JOB_NAME = "HelloJob";

    @Override
    public JobInstancePreExecuteCallback preExecuteCallback() {
        return new HelloJobPreExecuteCallback();
    }

    @Override
    public List<Task> createTasks() {
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(new HelloTask(i + 1, 10));
        }
        return tasks;
    }
}
