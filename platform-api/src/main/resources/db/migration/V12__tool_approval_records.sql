ALTER TABLE platform_record DROP CONSTRAINT IF EXISTS platform_record_resource_check;
ALTER TABLE platform_record ADD CONSTRAINT platform_record_resource_check CHECK (resource IN (
  'apps','builds','approvals','users','skills','mcps','quotas','audit',
  'models','aiapps','knowledge','documents','tools','evals','traces','prompt_versions','tool_approvals'
));
CREATE INDEX IF NOT EXISTS idx_platform_record_tool_approvals
  ON platform_record ((payload->>'status'), created_at DESC) WHERE resource='tool_approvals';
