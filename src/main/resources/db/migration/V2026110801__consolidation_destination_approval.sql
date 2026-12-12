-- Registry metadata only; no Dashboard database objects are touched.
CREATE TABLE consolidation_destinations (
 id bigserial PRIMARY KEY,
 agent_id varchar(255) NOT NULL REFERENCES agents(agent_id),
 status varchar(20) NOT NULL CHECK(status IN ('PENDING','APPROVED','REJECTED')),
 proposed_by varchar(255) NOT NULL,
 justification text NOT NULL,
 reviewed_by varchar(255), review_note text,
 created_at timestamptz NOT NULL DEFAULT now(), reviewed_at timestamptz,
 CHECK(status <> 'APPROVED' OR (reviewed_by IS NOT NULL AND reviewed_by <> proposed_by))
);
CREATE UNIQUE INDEX consolidation_one_pending_destination ON consolidation_destinations(status) WHERE status='PENDING';
