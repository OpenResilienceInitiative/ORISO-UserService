-- FE#2500: when a counsellor's absence was switched on, for the yearly 3 January check
-- ("absent since"). An absence without dates is stored without days, so nothing else
-- records its start. Absences already on before this column stay NULL (unknown).
ALTER TABLE consultant
  ADD COLUMN IF NOT EXISTS absent_since DATETIME NULL;
