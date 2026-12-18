CREATE TABLE IF NOT EXISTS gateway_route (
  id varchar(120) PRIMARY KEY,
  host varchar(255) NOT NULL UNIQUE,
  path varchar(500) NOT NULL DEFAULT '/**',
  uri varchar(1000) NOT NULL,
  route_order integer NOT NULL DEFAULT 0,
  auth boolean NOT NULL DEFAULT true,
  enabled boolean NOT NULL DEFAULT true,
  rate_limit integer NOT NULL DEFAULT 100 CHECK (rate_limit >= 0),
  retries integer NOT NULL DEFAULT 2 CHECK (retries >= 0),
  circuit_breaker boolean NOT NULL DEFAULT true,
  status varchar(20) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','PUBLISHED')),
  owner varchar(120) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
