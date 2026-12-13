-- UserService#1947, ADR-042 §4: the free texts next to the appointment values are stored
-- encrypted like them: the move proposal reason, a direct link's name and notes, and a group
-- appointment's title. Each gets a *_enc column (key version | nonce | AES-256-GCM ciphertext);
-- a row sealed while encryption is on keeps the plaintext column empty. The plaintext columns are
-- dropped in a later release, once every environment has encrypted its rows.
-- Sizes: UTF-8 takes up to 4 bytes a character, plus 32 bytes of key version, nonce and tag.

ALTER TABLE calendar_move_proposal
  ADD COLUMN IF NOT EXISTS reason_enc VARBINARY(2100) NULL;

-- An invite link's id is assigned by the database on insert, after the values are sealed, so a
-- random per-row id is bound into them instead. Rows written before this release get one here.
ALTER TABLE agency_invite_link
  ADD COLUMN IF NOT EXISTS name_enc VARBINARY(450) NULL,
  ADD COLUMN IF NOT EXISTS notes_enc VARBINARY(2100) NULL,
  ADD COLUMN IF NOT EXISTS crypto_row_id CHAR(36) NULL,
  ADD COLUMN IF NOT EXISTS key_tenant_id BIGINT NULL,
  ADD COLUMN IF NOT EXISTS key_version INT NULL;
UPDATE agency_invite_link SET crypto_row_id = UUID() WHERE crypto_row_id IS NULL;
CREATE INDEX IF NOT EXISTS idx_agency_invite_link_key
  ON agency_invite_link (key_tenant_id, key_version);

ALTER TABLE calendar_group_appointment
  ADD COLUMN IF NOT EXISTS title_enc VARBINARY(1100) NULL,
  ADD COLUMN IF NOT EXISTS key_tenant_id BIGINT NULL,
  ADD COLUMN IF NOT EXISTS key_version INT NULL;
CREATE INDEX IF NOT EXISTS idx_calendar_group_appointment_key
  ON calendar_group_appointment (key_tenant_id, key_version);
