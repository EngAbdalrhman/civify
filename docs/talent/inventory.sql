-- Run with a read-only PostgreSQL account. Output contains aggregate metadata only.
BEGIN READ ONLY;
SELECT current_database() AS database_name, current_setting('server_version') AS postgres_version,
       EXISTS (SELECT 1 FROM pg_extension WHERE extname='vector') AS vector_installed;
SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 5;
SELECT count(*) AS accounts, count(*) FILTER (WHERE is_email_verified AND status='ACTIVE'
    AND NOT is_deleted) AS active_verified FROM users;
SELECT count(*) AS saved_cvs, count(DISTINCT user_id) AS owners,
    count(*) FILTER (WHERE updated_at IS NULL) AS no_source_timestamp
FROM resumes WHERE is_deleted IS NOT TRUE;
SELECT count(*) AS metadata_rows, count(DISTINCT (f.bucket_name,f.storage_key)) AS referenced_objects,
    count(DISTINCT f.user_id) FILTER (WHERE u.id IS NOT NULL AND f.user_id>0) AS linked_accounts,
    count(*) FILTER (WHERE f.user_id<=0 OR u.id IS NULL) AS unassigned,
    count(*) FILTER (WHERE f.file_hash IS NULL OR f.file_hash !~ '^[0-9a-f]{64}$') AS missing_hash,
    count(*) FILTER (WHERE f.file_size BETWEEN 1 AND 5242880 AND lower(f.file_name) ~ '[.](pdf|docx)$'
      AND f.file_hash ~ '^[0-9a-f]{64}$' AND u.is_email_verified AND u.status='ACTIVE'
      AND NOT u.is_deleted AND f.user_id>0) AS possible_previews_across_buckets
FROM stored_files f LEFT JOIN users u ON u.id=f.user_id WHERE NOT f.is_deleted;
SELECT count(DISTINCT f.user_id) AS archive_owners_without_saved_resume
FROM stored_files f JOIN users u ON u.id=f.user_id
WHERE f.user_id>0 AND NOT f.is_deleted AND NOT EXISTS
    (SELECT 1 FROM resumes r WHERE r.user_id=f.user_id AND r.is_deleted IS NOT TRUE);
ROLLBACK;
