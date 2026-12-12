ALTER TABLE consolidation_runs ADD COLUMN schedule_group varchar(32) NOT NULL DEFAULT 'legacy';
DROP INDEX consolidation_daily_run;
CREATE UNIQUE INDEX consolidation_daily_run ON consolidation_runs(business_date,schedule_group) WHERE trigger_type='SCHEDULED';
