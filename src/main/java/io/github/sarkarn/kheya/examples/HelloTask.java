package io.github.sarkarn.kheya.examples;

import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.Task;
import lombok.extern.slf4j.Slf4j;

/** One task of the sample job: logs a line, which shows in the run's log. */
@Slf4j
public class HelloTask extends Task {

    private final int number;
    private final int of;

    public HelloTask(int number, int of) {
        super(new HelloTaskPostExecuteCallback());
        this.number = number;
        this.of = of;
    }

    @Override
    public JobTaskResult execute() {
        log.info("Hello from task {} of {}", number, of);
        return new JobTaskResult();
    }
}
