-- Persistent notifications, owned by the notifications module (ADR-0005). Payloads hold ids and
-- safe display fields only, never a location (ADR-0008).
CREATE TABLE notifications (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id    uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    kind       text        NOT NULL CHECK (kind IN ('friend_requested', 'friend_accepted', 'show_reminder',
                                                    'show_cancelled', 'show_rescheduled')),
    payload    jsonb       NOT NULL DEFAULT '{}',
    created_at timestamptz NOT NULL DEFAULT now(),
    read_at    timestamptz,
    -- One notification per user per key (e.g. one reminder per saved show). NULL never conflicts.
    dedupe_key text,
    CONSTRAINT notifications_user_dedupe_key UNIQUE (user_id, dedupe_key)
);

CREATE INDEX notifications_user_created_idx ON notifications (user_id, created_at DESC, id DESC);
CREATE INDEX notifications_user_unread_idx ON notifications (user_id) WHERE read_at IS NULL;

-- Events a consumer has already handled, so redeliveries are ignored (ADR-0005; used by P4-5).
CREATE TABLE processed_events (
    event_id     uuid        NOT NULL,
    consumer     text        NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer)
);

-- Ingestion's transactional outbox (ADR-0005; used by P4-4). id is the event envelope's id and
-- payload the whole envelope. created_at uses clock_timestamp() so rows written in one
-- transaction keep their order; the relay publishes unpublished rows by (created_at, id).
CREATE TABLE ingestion_outbox (
    id           uuid        PRIMARY KEY,
    type         text        NOT NULL,
    payload      jsonb       NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at timestamptz
);

CREATE INDEX ingestion_outbox_unpublished_idx ON ingestion_outbox (created_at, id) WHERE published_at IS NULL;
