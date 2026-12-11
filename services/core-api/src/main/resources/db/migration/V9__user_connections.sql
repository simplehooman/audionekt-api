-- Verified accounts a user linked on other platforms, from Discord's `connections` scope
-- (ADR-0006), kept for the Phase 6 credits work. No API exposes them yet. Each Discord sign-in
-- replaces the rows recorded through that identity.

CREATE TABLE user_connections (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    identity_id uuid NOT NULL REFERENCES identities (id) ON DELETE CASCADE,
    type        text NOT NULL,
    name        text NOT NULL,
    visibility  text NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT user_connections_visibility_check CHECK (visibility IN ('public', 'private')),
    CONSTRAINT user_connections_identity_type_name_key UNIQUE (identity_id, type, name)
);

CREATE INDEX user_connections_user_id_idx ON user_connections (user_id);
