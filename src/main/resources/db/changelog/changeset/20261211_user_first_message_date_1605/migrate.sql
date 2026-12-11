-- ORISO-Frontend#1605: when an advice seeker sent their first enquiry. The session's message date
-- goes with the session, but sessions can be deleted or purged while the account stays (a deleted
-- Beratungsstelle, one of several chats deleted). The deletion of registrations without a first
-- message must still keep such an account, so the fact is kept on the account itself.
ALTER TABLE `user`
  ADD COLUMN IF NOT EXISTS first_message_date DATETIME NULL;

-- Accounts that already wrote: take the earliest message date of their remaining sessions.
UPDATE `user` u
  SET u.first_message_date = (
    SELECT MIN(s.enquiry_message_date) FROM session s
    WHERE s.user_id = u.user_id AND s.enquiry_message_date IS NOT NULL)
  WHERE u.first_message_date IS NULL
    AND EXISTS (
      SELECT 1 FROM session s2
      WHERE s2.user_id = u.user_id AND s2.enquiry_message_date IS NOT NULL);
