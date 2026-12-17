-- No backfill. Legacy discovery-v1 is neither a matching nor a sharing grant.
ALTER TABLE talent.publications ADD COLUMN shared_at timestamptz,
    ADD COLUMN country varchar(2) CHECK(country ~ '^[A-Z]{2}$');
ALTER TABLE talent.companies ADD COLUMN country varchar(2) CHECK(country ~ '^[A-Z]{2}$');
ALTER TABLE talent.contacts ADD COLUMN email_digest bytea;
ALTER TABLE talent.events ADD COLUMN notice text, ADD COLUMN reference_id uuid;
CREATE TABLE talent.withdrawals (
    company_id uuid NOT NULL REFERENCES talent.companies ON DELETE CASCADE,
    ref uuid NOT NULL,
    scope text NOT NULL CHECK (scope IN ('PROFILE','EMAIL')),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(company_id,ref,scope)
);

CREATE VIEW talent.matchable AS
SELECT p.id,p.user_id,p.revision,v.title,v.skills,v.roles,p.country
FROM talent.publications p
JOIN talent.profile_versions v USING(user_id,revision)
JOIN users u ON u.id=p.user_id
WHERE v.approved AND p.notice='talent-v2' AND p.country IS NOT NULL AND u.status='ACTIVE'
  AND u.is_email_verified AND NOT u.is_deleted
  AND NOT EXISTS (SELECT 1 FROM talent.profile_versions n
                  WHERE n.user_id=p.user_id AND n.revision>p.revision);

CREATE OR REPLACE VIEW talent.eligible AS
SELECT m.* FROM talent.matchable m JOIN talent.publications p ON p.id=m.id
WHERE p.shared_at IS NOT NULL;

-- Gate every job/profile pair before any vector scoring or contact action.
CREATE VIEW talent.allowed_pairs AS
SELECT j.id AS job_id,c.id AS company_id,e.*
FROM talent.jobs j JOIN talent.companies c ON c.id=j.company_id
JOIN users u ON u.id=c.owner_id
JOIN talent.eligible e ON e.country=c.country AND e.user_id<>c.owner_id
WHERE c.state='VERIFIED' AND u.status='ACTIVE' AND u.is_email_verified AND NOT u.is_deleted;

CREATE FUNCTION talent.notify_withdrawal() RETURNS trigger LANGUAGE plpgsql AS '
BEGIN
    INSERT INTO talent.withdrawals(company_id,ref,scope)
    SELECT j.company_id,OLD.ref,CASE WHEN TG_OP=''DELETE'' THEN ''PROFILE'' ELSE ''EMAIL'' END
    FROM talent.jobs j WHERE j.id=OLD.job_id ON CONFLICT DO NOTHING;
    RETURN OLD;
END;
';
CREATE TRIGGER talent_contact_removed AFTER DELETE ON talent.contacts
FOR EACH ROW EXECUTE FUNCTION talent.notify_withdrawal();
CREATE TRIGGER talent_email_revoked AFTER UPDATE OF response ON talent.contacts
FOR EACH ROW WHEN (NEW.response='REVOKED') EXECUTE FUNCTION talent.notify_withdrawal();
