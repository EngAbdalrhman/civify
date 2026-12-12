-- Keep vector extension provisioning independent of the Career deployment.
-- Cast 384-dimensional real arrays to vector only in Talent ranking queries.
CREATE TABLE talent.companies (
    id uuid PRIMARY KEY,
    owner_id bigint UNIQUE NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name varchar(120) NOT NULL,
    website varchar(255) NOT NULL,
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','VERIFIED','SUSPENDED')),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE talent.events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor bigint REFERENCES users(id) ON DELETE SET NULL,
    action text NOT NULL,
    company_id uuid,
    revision integer,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- Each new grant gets an independent ID. Withdrawal also removes all prior
-- references, invitations, contact grants, and any in-flight lease.
CREATE TABLE talent.publications (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL UNIQUE,
    revision integer NOT NULL,
    notice text NOT NULL,
    granted_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (user_id, revision) REFERENCES talent.profile_versions ON DELETE CASCADE
);

CREATE TABLE talent.jobs (
    id uuid PRIMARY KEY,
    company_id uuid NOT NULL REFERENCES talent.companies ON DELETE CASCADE,
    title varchar(120) NOT NULL,
    description varchar(1500) NOT NULL,
    skills varchar(400) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX talent_jobs_company ON talent.jobs(company_id, created_at);

CREATE TABLE talent.index_tasks (
    id uuid PRIMARY KEY,
    publication_id uuid UNIQUE REFERENCES talent.publications ON DELETE CASCADE,
    job_id uuid UNIQUE REFERENCES talent.jobs ON DELETE CASCADE,
    CHECK (num_nonnulls(publication_id,job_id)=1),
    state text NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED','WORKING','READY','FAILED')),
    available_at timestamptz NOT NULL DEFAULT now(),
    lease uuid,
    attempts integer NOT NULL DEFAULT 0,
    model text,
    embedding real[],
    CHECK (state <> 'READY' OR (model IS NOT NULL AND embedding IS NOT NULL AND cardinality(embedding)=384))
);
CREATE INDEX talent_queue ON talent.index_tasks(available_at) WHERE state IN ('QUEUED','WORKING');

CREATE TABLE talent.contacts (
    ref uuid PRIMARY KEY,
    job_id uuid NOT NULL REFERENCES talent.jobs ON DELETE CASCADE,
    publication_id uuid NOT NULL REFERENCES talent.publications ON DELETE CASCADE,
    saved boolean NOT NULL DEFAULT false,
    response text CHECK (response IN ('PENDING','ACCEPTED','DECLINED','REVOKED')),
    invited_at timestamptz,
    UNIQUE(job_id,publication_id)
);

CREATE VIEW talent.eligible AS
SELECT p.id, p.user_id, p.revision, v.title, v.skills, v.roles
FROM talent.publications p
JOIN talent.profile_versions v USING(user_id,revision)
JOIN users u ON u.id=p.user_id
WHERE v.approved AND p.notice='discovery-v1' AND u.status='ACTIVE'
  AND u.is_email_verified AND NOT u.is_deleted
  AND NOT EXISTS (SELECT 1 FROM talent.profile_versions n
                  WHERE n.user_id=p.user_id AND n.revision>p.revision);

INSERT INTO permissions(name,description,category)
SELECT 'TALENT.VERIFY','Verify and suspend Talent employers','ADMIN'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name='TALENT.VERIFY');
INSERT INTO group_permissions(group_id,permission_id)
SELECT g.id,p.id FROM groups g CROSS JOIN permissions p
WHERE g.name='Super Admin' AND p.name='TALENT.VERIFY'
AND NOT EXISTS (SELECT 1 FROM group_permissions gp WHERE gp.group_id=g.id AND gp.permission_id=p.id);
