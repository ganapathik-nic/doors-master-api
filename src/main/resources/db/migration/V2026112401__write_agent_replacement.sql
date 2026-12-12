-- Verification belongs to a contract, instance AND Agent.
ALTER TABLE write_deployments DROP CONSTRAINT write_deployments_contract_id_instance_id_key;
ALTER TABLE write_deployments ADD CONSTRAINT write_deployments_contract_instance_agent_key
    UNIQUE(contract_id,instance_id,agent_id);

ALTER TABLE inbound_write_routes
    ADD COLUMN retired_at timestamptz,
    ADD COLUMN retired_by text,
    ADD COLUMN retirement_reason text,
    ADD CONSTRAINT inbound_write_retired_disabled CHECK (retired_at IS NULL OR enabled=false);

ALTER TABLE inbound_write_routes
    DROP CONSTRAINT inbound_write_routes_service_code_instance_id_client_id_key;
CREATE UNIQUE INDEX inbound_write_current_route
    ON inbound_write_routes(service_code,instance_id,client_id)
    WHERE retired_at IS NULL;

-- Persist destination before dispatch, including requests whose outcome is unknown.
CREATE TABLE inbound_write_request_destinations (
    client_id bigint NOT NULL,
    service_code varchar(40) NOT NULL,
    instance_id varchar(80) NOT NULL,
    request_id uuid NOT NULL,
    agent_id varchar(255) NOT NULL,
    route_id bigint NOT NULL REFERENCES inbound_write_routes(id),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(client_id,service_code,instance_id,request_id)
);
CREATE INDEX inbound_write_audit_destination
    ON inbound_write_audit(client_id,service_code,instance_id,request_id);
