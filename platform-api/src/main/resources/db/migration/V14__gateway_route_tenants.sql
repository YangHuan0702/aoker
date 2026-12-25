ALTER TABLE gateway_route ADD COLUMN IF NOT EXISTS tenant_id text NOT NULL DEFAULT 'default';
CREATE INDEX IF NOT EXISTS idx_gateway_route_tenant ON gateway_route(tenant_id, status, enabled);
