-- Consolidation owns separate state; existing query/write tables are unchanged.
CREATE TABLE consolidation_sources (
    source_code varchar(80) PRIMARY KEY,
    display_name varchar(200) NOT NULL,
    agent_id varchar(255) NOT NULL REFERENCES agents(agent_id),
    datacentre varchar(80) NOT NULL,
    profile_key varchar(100) NOT NULL,
    enabled boolean NOT NULL DEFAULT false,
    created_by varchar(255) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(agent_id, profile_key)
);
CREATE TABLE consolidation_template_versions (
    id bigserial PRIMARY KEY,
    dataset_code varchar(80) NOT NULL,
    revision integer NOT NULL CHECK(revision > 0),
    definition jsonb NOT NULL,
    definition_hash char(64) NOT NULL,
    status varchar(20) NOT NULL CHECK(status IN ('PENDING','APPROVED','REJECTED')),
    proposed_by varchar(255) NOT NULL,
    reviewed_by varchar(255),
    review_note text,
    created_at timestamptz NOT NULL DEFAULT now(),
    reviewed_at timestamptz,
    UNIQUE(dataset_code, revision),
    CHECK(status <> 'APPROVED' OR (reviewed_by IS NOT NULL AND reviewed_by <> proposed_by))
);
CREATE TABLE consolidation_runs (
    id uuid PRIMARY KEY,
    business_date date NOT NULL,
    trigger_type varchar(20) NOT NULL CHECK(trigger_type IN ('MANUAL','SCHEDULED')),
    status varchar(30) NOT NULL CHECK(status IN ('QUEUED','RUNNING','COMPLETED','COMPLETED_WITH_WARNINGS','FAILED')),
    requested_by varchar(255) NOT NULL,
    justification text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    dirty_generation bigint NOT NULL DEFAULT 0,
    refreshed_generation bigint NOT NULL DEFAULT 0,
    CHECK(refreshed_generation <= dirty_generation)
);
CREATE UNIQUE INDEX consolidation_daily_run ON consolidation_runs(business_date) WHERE trigger_type='SCHEDULED';
CREATE TABLE consolidation_dataset_runs (
    id uuid PRIMARY KEY,
    run_id uuid NOT NULL REFERENCES consolidation_runs(id),
    source_code varchar(80) NOT NULL REFERENCES consolidation_sources(source_code),
    source_snapshot jsonb NOT NULL,
    template_id bigint NOT NULL REFERENCES consolidation_template_versions(id),
    status varchar(20) NOT NULL DEFAULT 'QUEUED' CHECK(status IN ('QUEUED','RUNNING','COMPLETED','FAILED')),
    last_completed_stage varchar(20),
    UNIQUE(run_id,source_code,template_id)
);
CREATE TABLE consolidation_stage_runs (
    dataset_run_id uuid NOT NULL REFERENCES consolidation_dataset_runs(id),
    stage varchar(20) NOT NULL CHECK(stage IN ('EXTRACT','LOAD','MERGE','HISTORY','RECONCILE')),
    ordinal integer NOT NULL CHECK(ordinal BETWEEN 0 AND 4),
    status varchar(20) NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','RUNNING','SUCCEEDED','FAILED')),
    attempt integer NOT NULL DEFAULT 0,
    operation_id uuid NOT NULL,
    lease_until timestamptz,
    started_at timestamptz,
    completed_at timestamptz,
    error_code varchar(100),
    error_message text,
    result jsonb,
    PRIMARY KEY(dataset_run_id,stage),
    UNIQUE(dataset_run_id,ordinal)
);
CREATE TABLE consolidation_batches (
    batch_id uuid PRIMARY KEY,
    dataset_run_id uuid NOT NULL UNIQUE REFERENCES consolidation_dataset_runs(id),
    sha256 char(64) NOT NULL,
    byte_count bigint NOT NULL CHECK(byte_count >= 0),
    row_count bigint NOT NULL CHECK(row_count >= 0),
    producer_agent varchar(255) NOT NULL,
    acknowledged_at timestamptz,
    loaded_at timestamptz
);
CREATE TABLE consolidation_reconciliation (
    dataset_run_id uuid PRIMARY KEY REFERENCES consolidation_dataset_runs(id),
    source_count bigint NOT NULL,
    dashboard_count bigint NOT NULL,
    checked_at timestamptz NOT NULL DEFAULT now(),
    CHECK(source_count >= 0 AND dashboard_count >= 0)
);
CREATE TABLE consolidation_events (
    id bigserial PRIMARY KEY,
    run_id uuid REFERENCES consolidation_runs(id),
    actor varchar(255) NOT NULL,
    action varchar(80) NOT NULL,
    details jsonb NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX consolidation_run_history ON consolidation_runs(created_at DESC);
CREATE INDEX consolidation_source_history ON consolidation_dataset_runs(source_code,run_id);
