-- A user's watchlist of shows, venues and places (ADR-0003). item_id points into another
-- module's table, so there's no foreign key; reads re-check that each item still exists and is
-- visible to the user.
CREATE TABLE saved_items (
    user_id    uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    item_type  text        NOT NULL CHECK (item_type IN ('show', 'venue', 'place')),
    item_id    uuid        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, item_type, item_id)
);

CREATE INDEX saved_items_user_created_idx ON saved_items (user_id, created_at DESC, item_id DESC);
