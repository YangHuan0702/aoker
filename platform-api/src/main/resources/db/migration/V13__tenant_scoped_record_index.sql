CREATE INDEX IF NOT EXISTS idx_platform_record_tenant_resource
  ON platform_record ((payload->>'tenantId'), resource, id);
