ALTER TABLE consolidation_destinations ADD COLUMN destination_key varchar(80) NOT NULL DEFAULT 'dashboard';
ALTER TABLE consolidation_destinations ADD COLUMN destination_name varchar(200) NOT NULL DEFAULT 'Dashboard';
ALTER TABLE consolidation_destinations ADD COLUMN environment varchar(30) NOT NULL DEFAULT 'TESTING';
ALTER TABLE consolidation_destinations ADD COLUMN db_host varchar(255);
ALTER TABLE consolidation_destinations ADD COLUMN db_port integer CHECK(db_port BETWEEN 1 AND 65535);
ALTER TABLE consolidation_destinations ADD COLUMN db_name varchar(100);
ALTER TABLE consolidation_destinations ADD COLUMN db_user varchar(100);
ALTER TABLE consolidation_destinations ADD COLUMN db_password_cipher text;
DROP INDEX consolidation_one_pending_destination;
CREATE UNIQUE INDEX consolidation_one_pending_destination ON consolidation_destinations(destination_key) WHERE status='PENDING';
ALTER TABLE consolidation_runs ADD COLUMN destination_id bigint REFERENCES consolidation_destinations(id);
CREATE VIEW consolidation_active_destinations AS
 SELECT DISTINCT ON (destination_key) * FROM consolidation_destinations
 WHERE status='APPROVED' ORDER BY destination_key,reviewed_at DESC,id DESC;
