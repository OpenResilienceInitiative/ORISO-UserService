-- UserService#1880, ADR-042 §2: when the statistics recorder first held this appointment back
-- (its tenant's statistics switch could not be read). Processing metadata, no personal data. The
-- retention purge deletes an uncounted appointment only once it has been held back for the grace
-- period, so a restored dump or a short TenantService outage never deletes rows uncounted. NULL for
-- rows never held back; cleared when the row is counted.
ALTER TABLE session_appointment
  ADD COLUMN IF NOT EXISTS stat_held_since DATETIME(6) NULL;
