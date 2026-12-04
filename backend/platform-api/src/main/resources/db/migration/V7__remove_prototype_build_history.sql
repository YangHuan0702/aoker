-- Remove prototype build rows that were created by the console demo actions.
-- User-submitted builds are preserved unless they reference a known prototype app.
DELETE FROM platform_record
WHERE resource = 'builds'
  AND (
    payload->>'source' = '控制台演示'
    OR payload->>'appId' IN (
      'sales-weekly-report',
      'hr-leave-board',
      'fab-yield-viewer',
      'it-asset-form',
      'old-budget-tool'
    )
    OR id IN ('build-128', 'build-127', 'build-126')
  );
