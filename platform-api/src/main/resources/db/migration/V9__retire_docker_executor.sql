-- Preserve the handoff timestamp used by both the former Docker and Jenkins flows.
-- Keep published build history, logs and gateway routes intact.
UPDATE platform_record
SET payload = (payload - 'executorSubmittedAt')
    || CASE
         WHEN payload->>'pipelineSubmittedAt' IS NULL
           THEN jsonb_build_object('pipelineSubmittedAt', payload->'executorSubmittedAt')
         ELSE '{}'::jsonb
       END
WHERE resource = 'builds' AND payload ? 'executorSubmittedAt';

DROP TABLE IF EXISTS executor_deployment_slot;
