-- ORISO-Frontend#1605: when a rule was switched on by its deployment, recorded on the database's
-- UTC clock (independent of the session time zone). The application reads the row and compares
-- registrations against it; no property or manual step per environment is involved.
CREATE TABLE IF NOT EXISTS feature_activation (
  feature VARCHAR(100) NOT NULL PRIMARY KEY,
  active_since DATETIME(6) NOT NULL
);

-- INSERT IGNORE: a recorded activation is never moved, not even by a replayed migration.
INSERT IGNORE INTO feature_activation (feature, active_since)
  VALUES ('registration-without-first-message-deletion', UTC_TIMESTAMP(6));
