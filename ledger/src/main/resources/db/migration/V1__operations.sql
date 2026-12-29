CREATE TABLE provider (
  id CHAR(36) PRIMARY KEY,
  owner VARCHAR(32) NOT NULL,
  label VARCHAR(64) NOT NULL,
  endpoint VARCHAR(512) NOT NULL,
  secret VARCHAR(2048) NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE business_line (
  id CHAR(36) PRIMARY KEY,
  owner VARCHAR(32) NOT NULL,
  label VARCHAR(64) NOT NULL,
  provider_id CHAR(36) NOT NULL REFERENCES provider(id),
  key_hash CHAR(64) NOT NULL UNIQUE,
  hint VARCHAR(8) NOT NULL,
  enabled BOOLEAN NOT NULL,
  daily BIGINT NOT NULL,
  burst BIGINT NOT NULL,
  rpm INT NOT NULL,
  policy VARCHAR(16) NOT NULL,
  model VARCHAR(64) NOT NULL,
  backup VARCHAR(64) NOT NULL,
  detect_json BOOLEAN NOT NULL,
  primary_channel VARCHAR(32) NOT NULL,
  escalation_channel VARCHAR(32) NOT NULL,
  escalate_minutes INT NOT NULL,
  sandbox BOOLEAN NOT NULL,
  INDEX (owner)
);

CREATE TABLE model_call (
  id CHAR(36) PRIMARY KEY,
  line_id CHAR(36) NOT NULL REFERENCES business_line(id),
  client_id VARCHAR(80) NOT NULL,
  visitor VARCHAR(96) NOT NULL,
  started BIGINT NOT NULL,
  finished BIGINT,
  model VARCHAR(64) NOT NULL,
  downgraded BOOLEAN NOT NULL,
  state VARCHAR(16) NOT NULL,
  reserved BIGINT NOT NULL,
  cost BIGINT,
  input_tokens BIGINT,
  output_tokens BIGINT,
  reason VARCHAR(40),
  incident_id CHAR(36),
  UNIQUE (line_id, client_id),
  INDEX (line_id, started),
  INDEX (line_id, visitor, started),
  INDEX (line_id, reason, finished),
  INDEX (state, started)
);

CREATE TABLE incident (
  id CHAR(36) PRIMARY KEY,
  line_id CHAR(36) NOT NULL REFERENCES business_line(id),
  reason VARCHAR(40) NOT NULL,
  active BOOLEAN DEFAULT TRUE,
  hits INT NOT NULL,
  opened BIGINT NOT NULL,
  last_hit BIGINT NOT NULL,
  assigned VARCHAR(32),
  acknowledged BIGINT,
  resolved BIGINT,
  due BIGINT NOT NULL,
  escalated BIGINT,
  summary VARCHAR(256) NOT NULL,
  UNIQUE (line_id, reason, active),
  INDEX (active, due)
);

CREATE TABLE delivery (
  id CHAR(36) PRIMARY KEY,
  line_id CHAR(36) NOT NULL REFERENCES business_line(id),
  incident_id CHAR(36) REFERENCES incident(id),
  level_no INT NOT NULL,
  channel VARCHAR(32) NOT NULL,
  status VARCHAR(16) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  available BIGINT NOT NULL,
  batch CHAR(36),
  completed BIGINT,
  UNIQUE (incident_id, level_no),
  INDEX (status, available)
);
