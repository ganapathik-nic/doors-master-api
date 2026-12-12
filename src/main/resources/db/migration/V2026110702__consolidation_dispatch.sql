ALTER TABLE consolidation_runs ADD COLUMN refresh_status varchar(20) NOT NULL DEFAULT 'PENDING'
    CHECK(refresh_status IN ('PENDING','RUNNING','SUCCEEDED','FAILED'));
ALTER TABLE consolidation_runs ADD COLUMN refresh_operation_id uuid;
ALTER TABLE consolidation_runs ADD COLUMN refresh_attempt integer NOT NULL DEFAULT 0;
ALTER TABLE consolidation_runs ADD COLUMN refresh_generation bigint;
ALTER TABLE consolidation_runs ADD COLUMN refresh_lease_until timestamptz;
ALTER TABLE consolidation_runs ADD COLUMN refresh_error_code varchar(100);
CREATE INDEX consolidation_pending_stages ON consolidation_stage_runs(status,lease_until);
