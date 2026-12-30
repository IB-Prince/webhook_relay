-- A delivery carries its source, and both foreign keys include it. So the database itself refuses to send one source's
-- event to another source's destination.
ALTER TABLE event ADD CONSTRAINT event_id_source_key UNIQUE (id, source_id);
ALTER TABLE destination ADD CONSTRAINT destination_id_source_key UNIQUE (id, source_id);

ALTER TABLE delivery DROP CONSTRAINT delivery_event_id_fkey;
ALTER TABLE delivery DROP CONSTRAINT delivery_destination_id_fkey;
ALTER TABLE delivery ADD COLUMN source_id uuid;
UPDATE delivery d SET source_id = e.source_id FROM event e WHERE e.id = d.event_id;
ALTER TABLE delivery ALTER COLUMN source_id SET NOT NULL;
ALTER TABLE delivery ADD CONSTRAINT delivery_event_fkey
    FOREIGN KEY (event_id, source_id) REFERENCES event (id, source_id);
ALTER TABLE delivery ADD CONSTRAINT delivery_destination_fkey
    FOREIGN KEY (destination_id, source_id) REFERENCES destination (id, source_id);
