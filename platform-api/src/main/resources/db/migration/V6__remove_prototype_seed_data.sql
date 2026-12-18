-- Remove the fixed prototype rows inserted by V2/V3. Scope every delete to the
-- known seed identifiers so application data created later remains untouched.
DELETE FROM gateway_route
WHERE id IN ('sales-weekly-report', 'hr-leave-board', 'fab-yield-viewer', 'platform-console');

DELETE FROM platform_record
WHERE (resource, id) IN (
  ('apps', 'sales-weekly-report'),
  ('apps', 'hr-leave-board'),
  ('apps', 'fab-yield-viewer'),
  ('apps', 'it-asset-form'),
  ('apps', 'old-budget-tool'),
  ('builds', 'build-128'),
  ('builds', 'build-127'),
  ('builds', 'build-126'),
  ('approvals', 'approval-1'),
  ('approvals', 'approval-2'),
  ('approvals', 'approval-3'),
  ('users', 'hong.gildong'),
  ('users', 'kim.minji'),
  ('users', 'park.manager'),
  ('users', 'admin.platform'),
  ('users', 'lee.sungho'),
  ('users', 'choi.yuna'),
  ('skills', 'internal-app-builder'),
  ('skills', 'data-access-guide'),
  ('skills', 'report-page-kit'),
  ('mcps', 'gitlab-internal'),
  ('mcps', 'report-api'),
  ('mcps', 'hr-org-api'),
  ('mcps', 'mes-readonly'),
  ('mcps', 'doc-search')
);

DELETE FROM platform_record
WHERE resource = 'quotas'
  AND (id, payload->>'used', payload->>'total') IN (
    ('销售运营', '6', '10'),
    ('制造', '9', '10'),
    ('人力', '2', '8'),
    ('财务', '3', '8'),
    ('IT', '4', '10'),
    ('采购', '1', '6')
  );
