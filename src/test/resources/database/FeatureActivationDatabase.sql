-- H2 fixture for the JDBC-owned feature activation table (ORISO-Frontend#1605). In MariaDB the
-- Liquibase changeset 20261219_registration_deletion_activation_1605 creates it and records the
-- time it ran; here the fixture's start stands in for that deployment.
CREATE TABLE IF NOT EXISTS feature_activation (
 feature VARCHAR(100) NOT NULL PRIMARY KEY,
 active_since DATETIME(6) NOT NULL
);
INSERT IGNORE INTO feature_activation(feature,active_since)
 VALUES('registration-without-first-message-deletion',CURRENT_TIMESTAMP(6));
