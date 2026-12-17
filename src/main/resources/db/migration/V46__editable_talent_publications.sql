-- A publication stays pinned to the revision the candidate applied to it.
-- Later drafts or approvals no longer hide it; the candidate applies a newer
-- approved revision explicitly through PUT /v1/talent/me/publication.
CREATE OR REPLACE VIEW talent.matchable AS
SELECT p.id,p.user_id,p.revision,v.title,v.skills,v.roles,p.country
FROM talent.publications p
JOIN talent.profile_versions v USING(user_id,revision)
JOIN users u ON u.id=p.user_id
WHERE v.approved AND p.notice='talent-v2' AND p.country IS NOT NULL AND u.status='ACTIVE'
  AND u.is_email_verified AND NOT u.is_deleted;

-- Legacy discovery-v1 grants authorize nothing. Stop their queued work so the
-- worker queue does not carry rows it can never claim.
UPDATE talent.index_tasks SET state='FAILED', lease=NULL
WHERE state IN ('QUEUED','WORKING')
  AND publication_id IN (SELECT id FROM talent.publications WHERE notice<>'talent-v2');
