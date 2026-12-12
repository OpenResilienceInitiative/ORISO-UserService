-- UserService#1880, ADR-042 §4: start, end and kind (blocker: and note) are stored encrypted.
-- Each value gets a *_enc column (key version | nonce | AES-256-GCM ciphertext). The plaintext
-- columns become nullable: a row sealed while encryption is on keeps them empty. They are dropped
-- in a later release, once every environment has encrypted its rows.
-- key_tenant_id/key_version name the data key a row is sealed with, so re-encryption after a
-- rotation finds the rows of an old key version without opening them.

ALTER TABLE session_appointment
  MODIFY start_time DATETIME(6) NULL,
  MODIFY end_time DATETIME(6) NULL,
  ADD COLUMN IF NOT EXISTS start_time_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS end_time_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS kind_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS key_tenant_id BIGINT NULL,
  ADD COLUMN IF NOT EXISTS key_version INT NULL;
CREATE INDEX IF NOT EXISTS idx_session_appointment_key
  ON session_appointment (key_tenant_id, key_version);

ALTER TABLE calendar_move_proposal
  MODIFY proposed_start DATETIME(6) NULL,
  MODIFY proposed_end DATETIME(6) NULL,
  MODIFY entry_start DATETIME(6) NULL,
  MODIFY entry_end DATETIME(6) NULL,
  ADD COLUMN IF NOT EXISTS proposed_start_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS proposed_end_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS entry_start_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS entry_end_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS key_tenant_id BIGINT NULL,
  ADD COLUMN IF NOT EXISTS key_version INT NULL;
CREATE INDEX IF NOT EXISTS idx_calendar_move_proposal_key
  ON calendar_move_proposal (key_tenant_id, key_version);

ALTER TABLE calendar_colleague_appointment
  MODIFY start_time DATETIME(6) NULL,
  MODIFY end_time DATETIME(6) NULL,
  MODIFY kind VARCHAR(16) NULL,
  ADD COLUMN IF NOT EXISTS start_time_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS end_time_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS kind_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS key_tenant_id BIGINT NULL,
  ADD COLUMN IF NOT EXISTS key_version INT NULL;
CREATE INDEX IF NOT EXISTS idx_calendar_colleague_appointment_key
  ON calendar_colleague_appointment (key_tenant_id, key_version);

ALTER TABLE calendar_blocker
  MODIFY start_time DATETIME(6) NULL,
  MODIFY end_time DATETIME(6) NULL,
  ADD COLUMN IF NOT EXISTS start_time_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS end_time_enc VARBINARY(96) NULL,
  ADD COLUMN IF NOT EXISTS note_enc VARBINARY(1100) NULL,
  ADD COLUMN IF NOT EXISTS key_tenant_id BIGINT NULL,
  ADD COLUMN IF NOT EXISTS key_version INT NULL;
CREATE INDEX IF NOT EXISTS idx_calendar_blocker_key
  ON calendar_blocker (key_tenant_id, key_version);

-- ADR-042 §5: what a conversation keeps once its appointments are deleted. The number of
-- appointments that took place and the date (no time, no kind) of the last one, sealed like the
-- appointment times.
CREATE TABLE IF NOT EXISTS session_appointment_summary (
  session_id BIGINT UNSIGNED NOT NULL,
  appointment_count INT NOT NULL DEFAULT 0,
  last_date VARCHAR(10) NULL,
  last_date_enc VARBINARY(96) NULL,
  purged_last_date VARCHAR(10) NULL,
  purged_last_date_enc VARBINARY(96) NULL,
  key_tenant_id BIGINT NULL,
  key_version INT NULL,
  PRIMARY KEY (session_id),
  KEY idx_session_appointment_summary_key (key_tenant_id, key_version),
  CONSTRAINT fk_session_appointment_summary_session FOREIGN KEY (session_id)
    REFERENCES session (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ADR-042 §4: the blockers a one-off Sprechstunde was released over keep no times in plaintext.
-- A keyed fingerprint (HMAC-SHA256 of blocker id, start and end, key derived from the master key)
-- tells whether the blocker is unchanged; the time columns are emptied by the maintenance run.
ALTER TABLE calendar_consultation_once_blocker
  MODIFY start_time DATETIME(6) NULL,
  MODIFY end_time DATETIME(6) NULL,
  ADD COLUMN IF NOT EXISTS fingerprint VARBINARY(32) NULL;
