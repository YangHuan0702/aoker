CREATE TABLE IF NOT EXISTS ai_app_usage (
  app_id varchar(160) NOT NULL,
  usage_day date NOT NULL,
  reserved_tokens bigint NOT NULL DEFAULT 0 CHECK (reserved_tokens >= 0),
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (app_id, usage_day)
);
