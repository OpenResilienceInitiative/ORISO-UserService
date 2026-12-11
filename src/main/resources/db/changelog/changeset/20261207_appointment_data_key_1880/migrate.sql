-- UserService#1880, ADR-042 §4: one appointment data key per tenant, in versions, each wrapped
-- by the master key that lives outside the database (Kubernetes secret). No key in plain here.
CREATE TABLE IF NOT EXISTS appointment_data_key (
  tenant_id BIGINT(21) NOT NULL,
  version INT NOT NULL,
  wrapped_key VARBINARY(128) NOT NULL,
  master_key_id VARCHAR(32) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY (tenant_id, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
