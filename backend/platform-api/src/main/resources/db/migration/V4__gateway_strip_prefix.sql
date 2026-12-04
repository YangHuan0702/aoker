ALTER TABLE gateway_route ADD COLUMN IF NOT EXISTS strip_prefix integer NOT NULL DEFAULT 0 CHECK (strip_prefix >= 0);
