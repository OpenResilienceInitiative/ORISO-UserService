-- UserService#1880, ADR-042 §3: counsellor statistics read counters instead of appointment rows,
-- so the rows can be deleted after their retention period. One counter per counsellor pseudonym
-- (HMAC, as consultant_message_stat), tenant, Berlin day of the start and kind.
CREATE TABLE IF NOT EXISTS consultant_appointment_stat (
  consultant_hmac VARCHAR(64) NOT NULL,
  tenant_id BIGINT(21) NOT NULL,
  stat_day DATE NOT NULL,
  kind VARCHAR(16) NOT NULL,
  realised_count INT NOT NULL DEFAULT 0,
  cancelled_count INT NOT NULL DEFAULT 0,
  PRIMARY KEY (consultant_hmac, tenant_id, stat_day, kind)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- The appointment is in the counters. Existing rows start unmarked: the recorder's first run
-- counts them, which is the one-off backfill.
ALTER TABLE session_appointment
  ADD COLUMN IF NOT EXISTS stat_recorded BIT(1) NOT NULL DEFAULT b'0';

-- The counsellor an appointment was counted for, so a retraction after a handover takes it from the
-- right counter. Their id, not the pseudonym: beside session_id the pseudonym would map back to the
-- counsellor and their message statistics (UserService#1027); the id shows nothing the session row
-- does not. The application derives the pseudonym when it retracts.
ALTER TABLE session_appointment
  ADD COLUMN IF NOT EXISTS stat_consultant_id VARCHAR(36) NULL;

CREATE INDEX IF NOT EXISTS idx_session_appointment_stat_recorded
  ON session_appointment (stat_recorded, status);
