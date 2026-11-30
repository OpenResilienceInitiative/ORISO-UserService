-- FE#1134: the display (Anzeige / zoom) item can be pinned into the navigation rail.
-- The preference belongs to the profile so it follows the person across devices, for
-- counsellors and advice seekers alike. Pinned is the default, so existing rows get 1.
ALTER TABLE consultant
  ADD COLUMN IF NOT EXISTS display_via_sidebar TINYINT(1) NOT NULL DEFAULT 1;
ALTER TABLE `user`
  ADD COLUMN IF NOT EXISTS display_via_sidebar TINYINT(1) NOT NULL DEFAULT 1;
