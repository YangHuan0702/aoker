-- Serialize replacement of a route while allowing unrelated branches to deploy concurrently.
CREATE TABLE executor_deployment_slot (
    route_id varchar(120) PRIMARY KEY,
    build_id varchar(160) NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now()
);
