ALTER TABLE consolidation_runs ADD COLUMN IF NOT EXISTS refresh_started_at timestamptz;
ALTER TABLE consolidation_runs ADD COLUMN IF NOT EXISTS refresh_completed_at timestamptz;
