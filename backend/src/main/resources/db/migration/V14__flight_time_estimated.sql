ALTER TABLE flights ADD COLUMN time_estimated BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE flights ADD COLUMN arrival_estimated BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE flights SET time_estimated = TRUE, arrival_estimated = TRUE
 WHERE verification_json LIKE '%"method":"boarding-pass"%' AND EXTRACT(MINUTE FROM departure_at) = 0;
UPDATE flights SET arrival_estimated = TRUE WHERE verification_json LIKE '%"method":"manual"%';
