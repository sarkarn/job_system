-- Phase 1: richer run tracking, and times stored as UTC instants.

-- Timestamps become TIMESTAMP WITH TIME ZONE. Existing values are interpreted in the session time
-- zone; the PostgreSQL JDBC driver sets it to the JVM's zone, which is the zone they were written in.
ALTER TABLE job               ALTER COLUMN last_updated_date SET DATA TYPE TIMESTAMP WITH TIME ZONE;
ALTER TABLE job_instance      ALTER COLUMN start_time        SET DATA TYPE TIMESTAMP WITH TIME ZONE;
ALTER TABLE job_instance      ALTER COLUMN end_time          SET DATA TYPE TIMESTAMP WITH TIME ZONE;
ALTER TABLE job_instance      ALTER COLUMN last_updated_date SET DATA TYPE TIMESTAMP WITH TIME ZONE;
ALTER TABLE job_task_instance ALTER COLUMN start_time        SET DATA TYPE TIMESTAMP WITH TIME ZONE;
ALTER TABLE job_task_instance ALTER COLUMN end_time          SET DATA TYPE TIMESTAMP WITH TIME ZONE;
ALTER TABLE job_task_instance ALTER COLUMN last_updated_date SET DATA TYPE TIMESTAMP WITH TIME ZONE;

-- Who started the run, where, and what it did.
ALTER TABLE job_instance ADD COLUMN trigger_source VARCHAR(20);
ALTER TABLE job_instance ADD COLUMN environment    VARCHAR(50);
ALTER TABLE job_instance ADD COLUMN records_read   BIGINT  NOT NULL DEFAULT 0;
ALTER TABLE job_instance ADD COLUMN records_loaded BIGINT  NOT NULL DEFAULT 0;
ALTER TABLE job_instance ADD COLUMN records_failed BIGINT  NOT NULL DEFAULT 0;
ALTER TABLE job_instance ADD COLUMN pages          INTEGER NOT NULL DEFAULT 0;
ALTER TABLE job_instance ADD COLUMN error_class    VARCHAR(255);

ALTER TABLE job_task_instance ADD COLUMN attempts       INTEGER NOT NULL DEFAULT 0;
ALTER TABLE job_task_instance ADD COLUMN records_read   BIGINT  NOT NULL DEFAULT 0;
ALTER TABLE job_task_instance ADD COLUMN records_loaded BIGINT  NOT NULL DEFAULT 0;
ALTER TABLE job_task_instance ADD COLUMN records_failed BIGINT  NOT NULL DEFAULT 0;
ALTER TABLE job_task_instance ADD COLUMN pages          INTEGER NOT NULL DEFAULT 0;
ALTER TABLE job_task_instance ADD COLUMN error_class    VARCHAR(255);
