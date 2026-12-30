package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.db.entity.JobTaskInstance;

public interface JobTaskInstancePostExecuteCallback {

    void postJobTaskExecute(JobTaskInstance jobTaskInstance);
}
