CREATE TABLE source (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name           text        NOT NULL UNIQUE CHECK (length(name) BETWEEN 1 AND 100),
    signing_secret bytea       NOT NULL, -- encrypted by the application
    created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE destination (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    source_id  uuid        NOT NULL REFERENCES source,
    url        text        NOT NULL CHECK (url ~* '^https?://' AND length(url) <= 2048),
    enabled    boolean     NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (source_id, url)
);

CREATE TABLE event (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    source_id    uuid        NOT NULL REFERENCES source,
    external_id  text        NOT NULL CHECK (length(external_id) BETWEEN 1 AND 255),
    content_type text,
    body         bytea       NOT NULL, -- exact bytes received: the signature covers them
    received_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (source_id, external_id)
);

-- One row per event and destination. This table is also the work queue.
CREATE TABLE delivery (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id        uuid        NOT NULL REFERENCES event,
    destination_id  uuid        NOT NULL REFERENCES destination,
    status          text        NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'IN_PROGRESS', 'SUCCEEDED', 'DEAD')),
    run             int         NOT NULL DEFAULT 1 CHECK (run >= 1), -- a manual replay starts a new run
    attempt_count   int         NOT NULL DEFAULT 0 CHECK (attempt_count BETWEEN 0 AND 8), -- in this run
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    lease_token     uuid,
    lease_until     timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (event_id, destination_id),
    CONSTRAINT delivery_lease_check CHECK (
        (status = 'IN_PROGRESS') = (lease_token IS NOT NULL)
        AND (status = 'IN_PROGRESS') = (lease_until IS NOT NULL))
);

CREATE INDEX delivery_due_idx ON delivery (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX delivery_lease_idx ON delivery (lease_until) WHERE status = 'IN_PROGRESS';

CREATE TABLE delivery_attempt (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    delivery_id uuid        NOT NULL REFERENCES delivery,
    run         int         NOT NULL CHECK (run >= 1),
    attempt_no  int         NOT NULL CHECK (attempt_no BETWEEN 1 AND 8),
    outcome     text        NOT NULL DEFAULT 'IN_PROGRESS'
        CHECK (outcome IN ('IN_PROGRESS', 'SUCCEEDED', 'FAILED', 'ABANDONED')),
    http_status int,
    error       text,
    started_at  timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    UNIQUE (delivery_id, run, attempt_no),
    CONSTRAINT delivery_attempt_finished_check CHECK ((outcome = 'IN_PROGRESS') = (finished_at IS NULL))
);
