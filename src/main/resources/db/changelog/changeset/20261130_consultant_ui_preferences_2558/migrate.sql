-- ORISO-Frontend#2558: a counsellor's favourite defaults (calendar view, Gesprächskreis
-- format, conversation-list filter) used to live in the browser only; they now belong to
-- the profile so they follow the counsellor across browsers and devices. NULL means no
-- preference has been set, which is the behaviour every counsellor has today.
ALTER TABLE consultant
  ADD COLUMN IF NOT EXISTS ui_preferences JSON NULL;
