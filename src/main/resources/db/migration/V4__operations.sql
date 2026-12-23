-- Phase 4: at most one active run per job. A run claims its job with
--   UPDATE job SET running_instance_id = ? WHERE id = ? AND running_instance_id IS NULL
-- in the transaction that creates the run, and clears it in the one that finishes it.
-- No foreign key: retention deletes old runs, and a claim never points at an old run.
ALTER TABLE job ADD COLUMN running_instance_id BIGINT;
