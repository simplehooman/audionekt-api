-- Users grow the places layer (ADR-0007): they submit missing places and claim the ones they
-- run; an admin moderates both. Only commercial or public locations, never homes (ADR-0008).

ALTER TABLE places
    ADD COLUMN description text,
    ADD COLUMN claimed_at  timestamptz;

-- An approved submission becomes a place with one place_sources row, source = 'user'.
ALTER TABLE place_sources DROP CONSTRAINT place_sources_source_check;
ALTER TABLE place_sources ADD CONSTRAINT place_sources_source_check CHECK (source IN ('osm', 'overture', 'user'));

CREATE TABLE place_submissions (
    id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    submitter_id         uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name                 text        NOT NULL,
    category             text        NOT NULL,
    description          text,
    address_line1        text,
    address_line2        text,
    city                 text,
    state                text,
    postal_code          text,
    country              text,
    website              text,
    phone                text,
    location             geography(Point, 4326) NOT NULL,
    metro_id             uuid        NOT NULL REFERENCES metros (id),
    -- The submitter confirmed it's a commercial or public location, not a home.
    commercial_or_public boolean     NOT NULL CHECK (commercial_or_public),
    status               text        NOT NULL DEFAULT 'pending',
    reviewer_id          uuid        REFERENCES users (id) ON DELETE SET NULL,
    review_note          text,
    reviewed_at          timestamptz,
    place_id             uuid        REFERENCES places (id) ON DELETE SET NULL,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT place_submissions_category_check
        CHECK (category IN ('recording_studio', 'rehearsal_space', 'record_store', 'instrument_store')),
    CONSTRAINT place_submissions_status_check CHECK (status IN ('pending', 'approved', 'rejected')),
    CONSTRAINT place_submissions_reviewed_check CHECK ((status = 'pending') = (reviewed_at IS NULL))
);

CREATE INDEX place_submissions_submitter_idx ON place_submissions (submitter_id, created_at DESC, id DESC);
CREATE INDEX place_submissions_pending_idx ON place_submissions (created_at, id) WHERE status = 'pending';

CREATE TABLE place_claims (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    place_id    uuid        NOT NULL REFERENCES places (id) ON DELETE CASCADE,
    claimant_id uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    evidence    text        NOT NULL,
    status      text        NOT NULL DEFAULT 'pending',
    reviewer_id uuid        REFERENCES users (id) ON DELETE SET NULL,
    review_note text,
    reviewed_at timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT place_claims_status_check CHECK (status IN ('pending', 'approved', 'rejected')),
    CONSTRAINT place_claims_reviewed_check CHECK ((status = 'pending') = (reviewed_at IS NULL))
);

-- One pending claim per user per place.
CREATE UNIQUE INDEX place_claims_one_pending_idx ON place_claims (place_id, claimant_id) WHERE status = 'pending';
CREATE INDEX place_claims_claimant_idx ON place_claims (claimant_id, created_at DESC, id DESC);
CREATE INDEX place_claims_pending_idx ON place_claims (created_at, id) WHERE status = 'pending';

CREATE TABLE place_managers (
    place_id   uuid        NOT NULL REFERENCES places (id) ON DELETE CASCADE,
    user_id    uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (place_id, user_id)
);

CREATE INDEX place_managers_user_idx ON place_managers (user_id);
