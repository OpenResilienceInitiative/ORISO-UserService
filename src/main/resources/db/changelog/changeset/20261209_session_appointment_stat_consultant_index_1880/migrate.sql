-- UserService#1880: deleting a counsellor clears stat_consultant_id on the appointments counted for
-- them, inside the deletion's transaction. Without an index that update reads and locks the whole
-- session_appointment table, even for a counsellor with no counted appointments.
CREATE INDEX IF NOT EXISTS idx_session_appointment_stat_consultant
  ON session_appointment (stat_consultant_id);
