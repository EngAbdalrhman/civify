CREATE SCHEMA IF NOT EXISTS talent;

-- A private history per account. Approval does not grant discovery consent.
CREATE TABLE talent.profile_versions (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    revision integer NOT NULL CHECK (revision > 0),
    title varchar(160) NOT NULL,
    skills varchar(1500) NOT NULL,
    roles varchar(1500) NOT NULL,
    source_resume_id varchar(255),
    source_updated_at timestamp,
    approved boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, revision),
    CHECK ((source_resume_id IS NULL) = (source_updated_at IS NULL))
);
