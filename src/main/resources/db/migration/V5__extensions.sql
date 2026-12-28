-- Phase 5.

-- 5.1 The definition each run used, for audit. One row per distinct definition (the hash is
-- SHA-256 of its canonical JSON, with credentials masked); runs point at it by hash.
CREATE TABLE job_definition (
    hash       VARCHAR(64)  PRIMARY KEY,
    job_code   VARCHAR(100) NOT NULL,
    content    TEXT         NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

ALTER TABLE job_instance ADD COLUMN definition_hash VARCHAR(64);

-- 5.2 A run that processed again the failed records of an earlier run (POST /api/runs/{id}/replay).
ALTER TABLE job_instance ADD COLUMN replay_of_id BIGINT REFERENCES job_instance (id);

-- 5.4 Several nodes. Each node stamps heartbeat_at on its runs; a RUNNING run whose heartbeat
-- is stale belongs to a node that stopped. A cancel asked of another node's run is left in
-- cancel_requested, and that node picks it up with its next heartbeat.
ALTER TABLE job_instance ADD COLUMN node_id          VARCHAR(100);
ALTER TABLE job_instance ADD COLUMN heartbeat_at     TIMESTAMP WITH TIME ZONE;
ALTER TABLE job_instance ADD COLUMN cancel_requested VARCHAR(500);

CREATE INDEX ix_job_instance_status ON job_instance (status);

-- ShedLock: one node runs each schedule slot, sweep and clean-up.
CREATE TABLE shedlock (
    name       VARCHAR(64)  NOT NULL PRIMARY KEY,
    lock_until TIMESTAMP    NOT NULL,
    locked_at  TIMESTAMP    NOT NULL,
    locked_by  VARCHAR(255) NOT NULL
);
