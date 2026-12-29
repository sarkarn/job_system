package com.nns.job.system.exec;

import com.nns.job.system.core.JobTaskResult;
import com.nns.job.system.core.Task;


@lombok.extern.slf4j.Slf4j
public class TestTask extends Task {

    public TestTask() {
        super( new TestJobTaskInstancePostExecuteCallback());
    }

    @Override
    public JobTaskResult execute() {
        log.info("Performing assigned Task");
        return new JobTaskResult();
    }
}
