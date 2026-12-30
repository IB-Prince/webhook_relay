-- Existing destinations start with a copy of their source's secret, so receivers that already work keep working.
ALTER TABLE destination ADD COLUMN signing_secret bytea; -- encrypted by the application
UPDATE destination d SET signing_secret = s.signing_secret FROM source s WHERE s.id = d.source_id;
ALTER TABLE destination ALTER COLUMN signing_secret SET NOT NULL;
