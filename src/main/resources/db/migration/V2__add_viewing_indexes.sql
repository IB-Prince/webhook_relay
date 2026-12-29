CREATE INDEX event_received_idx ON event (received_at DESC, id);
CREATE INDEX delivery_created_idx ON delivery (created_at DESC, id);
CREATE INDEX delivery_dead_idx ON delivery (created_at DESC, id) WHERE status = 'DEAD';
