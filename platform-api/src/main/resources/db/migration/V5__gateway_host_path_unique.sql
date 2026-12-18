ALTER TABLE gateway_route DROP CONSTRAINT IF EXISTS gateway_route_host_key;
CREATE UNIQUE INDEX IF NOT EXISTS uq_gateway_route_host_path ON gateway_route(host, path);
