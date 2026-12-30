-- Lets a worker find the next delivery of each destination without stepping over the backlog of a busy or disabled one.
CREATE INDEX delivery_destination_due_idx ON delivery (destination_id, next_attempt_at) WHERE status = 'PENDING';
DROP INDEX delivery_due_idx;
