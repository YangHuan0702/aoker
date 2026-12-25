ALTER TABLE platform_record DROP CONSTRAINT IF EXISTS platform_record_resource_check;
ALTER TABLE platform_record ADD CONSTRAINT platform_record_resource_check CHECK (resource IN (
  'apps','builds','approvals','users','skills','mcps','quotas','audit',
  'models','aiapps','knowledge','documents','tools','evals','traces','prompt_versions'
));
CREATE INDEX IF NOT EXISTS idx_platform_record_ai_resource ON platform_record(resource, updated_at DESC)
  WHERE resource IN ('models','aiapps','knowledge','documents','tools','evals','traces','prompt_versions');
