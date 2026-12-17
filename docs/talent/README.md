# Civify Talent · staging migration and acceptance test

Use both `feat/civify-talent` branches together. This pilot shares Career's existing authenticated host. It does not require a second domain or an MCP key. Start with an isolated staging database, a private test bucket, and synthetic accounts. The branch does not deploy itself.

## Privacy and country controls · 13 December 2026

V46 lets candidates edit while published; the publication keeps its revision until PUT /v1/talent/me/publication applies the latest approved one. It also fails queued work for legacy discovery-v1 grants. Use V45 and both updated builds together. Before upgrading, stop old workers and block Talent traffic. Confirm the migration and smoke tests before reopening. Never roll back to a server that treats every active index as employer-visible. If rollback is necessary, turn off the Talent pilot and workers until both applications enforce the same permissions.

- V45 does not promote discovery-v1 grants. They cannot be indexed or seen. The candidate clears the old permission on the Talent page before enabling matching. Original resumes remain untouched. Review residual legacy data for authorized cleanup.
- Record current residence as an ISO country code when enabling private matching. No IP inference, citizenship or GPS. A second, unchecked permission enables employer visibility for the same revision. Scope changes require stopping and restarting matching. No CV files are served to employers or verification admins. Email permission is specific to the invitation and account address. Stopping sharing removes the contact records and preserves private recommendations. Withdrawal messages are available on the hiring dashboard. Establish recipient follow-up and deletion procedures before launch.
- One verified country per employer. The verification admin must independently check the registration and hiring location and affirm the code. No organization or job can override it at search time. Previously verified organizations missing a country must be reviewed again. Use suspension for corrections. Confirm country changes through a separate reviewed migration, including withdrawal of any existing contact grants. This is application-level access control. It does not enforce data residency or restrict the physical location of a logged-in recruiter.
- Use the candidate's explicit file selection to read a recent CV for skills only. The new preview accepts PDF or DOCX up to 5 MiB without archiving it. Verify multipart temporary storage, request-size limits, log redaction and host isolation. Existing archive previews remain separately gated.
- Before using real people, obtain legal review of the Arabic and English notices and the actual deployment. Set Next build variables NEXT_PUBLIC_PRIVACY_CONTROLLER (full operator identity and contact), NEXT_PUBLIC_PRIVACY_DPO_EMAIL, NEXT_PUBLIC_PRIVACY_TRANSFERS_AR and NEXT_PUBLIC_PRIVACY_TRANSFERS_EN (applicable countries, processors and transfer basis). Verify the contact channel, retention and purge schedule including backups, consent records, processor contracts and applicable authorizations. These values cannot be inferred from the code. Keep a versioned copy of the deployed text and configuration. Version talent-v2 maps to the two checkboxes and each invitation's email action in the corresponding frontend release. Bump the version and require fresh consent for material changes.
- Reference [Egyptian PDPC consent guidance](https://pdpc.gov.eg/assets/pdf-data/Guidelines/DSConsent.pdf?csrt=11082648485996809314) and [privacy notice guidance](https://pdpc.gov.eg/assets/pdf-data/Guidelines/Privacy%20Notice.pdf?csrt=676774911597337175). Evaluate [EU territorial scope and transfers](https://eur-lex.europa.eu/eli/reg/2016/679/oj/eng) before offering the service to people in France. A matching filter does not determine legal applicability.

## What happens to existing CVs

| Starting point | Candidate action | What enters the index |
| --- | --- | --- |
| Saved resume in PostgreSQL | Select it on My CVs → Talent profile. Preview the selected revision. | Reviewed professional title, visible skills and role titles only. |
| Earlier R2 upload with valid owner and hash | Select the filename and choose Read selected file. Review suggested skills and supply title and roles. | The same approved profile. The file contributes editable suggestions only. |
| Several versions or both sources | Pick one base resume, add suggestions and edit the result. | One publication per account. A new publication replaces the previous one after withdrawal. |
| Guest, missing owner, global hash collision, missing object, unknown hash or changed bytes | Quarantine for reconciliation. Ask the verified owner to supply a fresh CV or enter facts manually. | None until approved and opted in. |

Owner estimate on 2026-12-12 is about 1,400 accounts and over 3,000 CVs. These are separate populations. A global upload hash can have skipped additional uploads. Never infer ownership from the hash, filename, email in a file or a timestamp. There is no bulk publication step. A stored file alone grants no recruiting consent.

### 1. Inventory before changes

Run [inventory.sql](inventory.sql) with a read-only connection against an existing Civify database. Check the real table names, owner types, soft-delete fields and last Flyway version. The script prints counts and migration status without reading resume JSON. If Flyway history is missing, reconcile the deployment history before continuing.

```bash
psql "$TALENT_READONLY_DSN" -v ON_ERROR_STOP=1 -f docs/talent/inventory.sql
```

For an optional metadata comparison, use an isolated Python environment with boto3 and psycopg 3. Supply the same read-only DSN, R2_ENDPOINT, R2_BUCKET and a bucket-scoped read-only AWS credential profile through your secret manager. Do not include credentials in scripts, screenshots or Git. From the backend root run

```bash
python -m pip install boto3 'psycopg[binary]'
python docs/talent/reconcile.py
```

The tool paginates ListObjectsV2 and compares key and size in memory. It never downloads file bodies or modifies either store. Unmatched objects can include unrelated assets. Investigate duplicate keys and conflicts privately before enabling archive previews. Counts of possible previews are provisional. A hash check happens on candidate request. Keep the bucket private and original objects intact.

### 2. Prepare staging

1. Back up and rehearse restoration. Use the production-like Spring profile with the staging datasource, Redis and other existing service settings. Check effective properties before boot. **The default application.properties contains ddl-auto=create.** Set `SPRING_JPA_HIBERNATE_DDL_AUTO=validate` on a compatible clone and `SPRING_FLYWAY_ENABLED=true`. Do not point an unconfigured local boot at existing data.
2. Verify V43 through V45 are unused on the merge target. Have the database owner provision pgvector on the server and execute `CREATE EXTENSION IF NOT EXISTS vector;` in the target database. Use the [pgvector installation instructions](https://github.com/pgvector/pgvector#installation) for the server version. Verify `SELECT extversion FROM pg_extension WHERE extname='vector';` and `SELECT ARRAY[1,0]::real[]::vector <=> ARRAY[1,0]::real[]::vector;` returns zero distance. The vector type must be visible on the application's search path.
3. Start the backend with Talent flags off. Existing Flyway applies [V43](../../src/main/resources/db/migration/V43__private_talent_profiles.sql) and [V44](../../src/main/resources/db/migration/V44__talent_pilot.sql) and [V45](../../src/main/resources/db/migration/V45__separate_talent_permissions.sql) even with flags off. V43 references public users. V44 creates pilot tables, the eligibility view, and TALENT.VERIFY for Super Admin. Check all three history entries succeeded. The migration role needs schema creation and permission-table writes. If using separate runtime roles, grant the app appropriate schema, sequence, table and view privileges.
4. Confirm the active database has the same physical fields as the migrations and inventory. Verify normal login, saved CV editing and export before enabling the pilot.

### 3. Run local multilingual embeddings

Use a private [Text Embeddings Inference service](https://huggingface.co/docs/text-embeddings-inference/quick_tour) with [multilingual-e5-small](https://huggingface.co/intfloat/multilingual-e5-small). This example assumes Linux x86-64 Docker and the backend on the same host. Choose a reviewed 40-character commit SHA from the [model history](https://huggingface.co/intfloat/multilingual-e5-small/commits/main) and record it with your release. Pin the [CPU image](https://huggingface.co/docs/text-embeddings-inference/supported_models) by digest after validation.

```bash
: "${E5_REVISION:?Set the reviewed model SHA first}"
docker run -d --name civify-talent-e5 --cpus 2 --memory 3g \
  -p 127.0.0.1:8092:80 -v civify-e5:/data \
  ghcr.io/huggingface/text-embeddings-inference:cpu-1.10 \
  --model-id intfloat/multilingual-e5-small --revision "$E5_REVISION" --pooling mean
curl -fsS http://127.0.0.1:8092/health
curl -fsS http://127.0.0.1:8092/embed -H 'Content-Type: application/json' \
  -d '{"inputs":"query: Java engineer","normalize":true,"truncate":true}' \
  | python -c 'import json,sys,math; a=json.load(sys.stdin); assert len(a)==1 and len(a[0])==384 and all(map(math.isfinite,a[0])); print("384 dimensions")'
```

The container limits are starting values for staging. Measure memory and latency. For a containerized backend use private service DNS instead of host loopback. Keep the endpoint internal, disable payload logging and never route candidate data to an unapproved provider.

### 4. Enable both applications

Set these **Spring** environment variables before restart. Use the exact same model revision as the inference server. One enabled worker processes one item per poll in a background virtual thread. The inference container handles model compute.

```bash
export CIVIFY_TALENT_ENABLED=true
export CIVIFY_TALENT_PILOT=true
export CIVIFY_TALENT_WORKER=true
export CIVIFY_TALENT_EMBED_URL=http://127.0.0.1:8092/embed
export CIVIFY_TALENT_MODEL="multilingual-e5-small:${E5_REVISION}:v1"
export CIVIFY_TALENT_POLL_MS=3000
export CIVIFY_TALENT_ARCHIVE=true
```

Enable ARCHIVE only after reconciliation and approval for candidate-initiated parsing. It also requires the existing civify.r2.enabled, bucket, endpoint, access-key and secret-key settings. Keep it off for the PostgreSQL-only path. Scans, encrypted PDFs, PDFs above 15 pages, files above 5 MiB, unsupported formats and unrecognized skills need manual review. DOCX suggestions use paragraphs. This path does not invoke OCR, upload again, use credits or send file bytes to E5. The approved text can include candidate edits. Review for contact details before publication.

Set **Next.js** build variables `NEXT_PUBLIC_TALENT_ENABLED=true` and `NEXT_PUBLIC_TALENT_PILOT=true` alongside the existing staging `NEXT_PUBLIC_API_URL` ending in `/apis`. Rebuild and restart. Check `/apis/v1/talent/dashboard` with a signed-in session. The client already prefixes requests appropriately. For a private-only rollout keep both pilot flags and the worker off.

### 5. One complete test pass

Use separate browser profiles for candidate A, recruiter B, super admin C and unrelated recruiter D. Use verified, active staging users. The examples use English paths. Repeat with `/ar` and check RTL. Refresh screens after background work or actions in another session.

| Step | Action | Expected result |
| --- | --- | --- |
| 1 | A saves two synthetic CVs. Include Java, SQL and a hidden item. Open `/en/app/resumes` → Talent profile. Select a CV and preview twice. | The hidden item and contact fields stay out. Preview does not write or consume credits. |
| 2 | Optional R2 test. Use a synthetic owner-linked DOCX containing PostgreSQL and Docker, with matching SHA-256 and size in stored_files. Select it on `/en/app/talent`. | Recognized skills appear as edits. A different account cannot list or preview it. A wrong digest must fail. No original file changes. |
| 3 | A sets title Engineer, roles Developer, skills Java, SQL. Save draft and approve. | Still private. No publication and no embedding task. Try editing from another tab with an older revision and expect conflict. |
| 4 | B opens `/en/app/employer`, registers a name, HTTPS domain and Egypt as hiring country. C checks the organization independently and opens `/en/admin/talent` to verify. | B cannot search before verification or verify its own company. The admin needs dashboard access and TALENT.VERIFY. Re-login after permission changes. |
| 5 | B confirms a job with title Backend Engineer, a description and required skills Java, Docker. Wait for READY and refresh. | With only the synthetic cohort, A is absent until publication. |
| 6 | A chooses Egypt and enables private recommendations. Refresh until READY. Confirm A gets recommendations, and B still sees no A. Then enable the separate employer visibility permission and refresh B. | A appears once. Coverage is 50%. Java is evidenced. Docker needs clarification. No account email or original CV appears. |
| 7 | B shortlists A, toggles shortlist view and sends an invitation. D registers another verified company in France and confirms the same job. Confirm A is absent from its results. Add a France-based candidate with identical skills. Confirm B cannot see that candidate. D attempts to use B's job or reference. | A sees an in-app invitation. Duplicate invitation and D's cross-company actions fail. |
| 8 | A accepts and shares account email. B refreshes. A stops sharing. B refreshes again. | Email appears only for the accepted opportunity and disappears on revocation. Use a second job to test declining. |
| 9 | C suspends B. B refreshes, then C re-verifies. A stops sharing while a result page is open. Confirm private recommendations continue, B sees the withdrawal reference, and the previous invitation cannot be reused. Then A stops matching. | Suspension blocks access. After withdrawal, reads return no A, old references fail and vector, invitations and contact grants are deleted. Already viewed information cannot be recalled. |
| 10 | A edits, saves, approves and grants again. Withdraw during indexing. Finally delete the Talent profile. | A stale worker cannot restore visibility. Original Career resumes and R2 files are unchanged. |

### 6. Inspect, retry and roll back

```sql
SELECT state, count(*), max(attempts) FROM talent.index_tasks GROUP BY state;
SELECT model, cardinality(embedding), count(*) FROM talent.index_tasks
WHERE state='READY' GROUP BY model, cardinality(embedding);
SELECT count(*) AS privately_indexed FROM talent.matchable e
JOIN talent.index_tasks t ON t.publication_id=e.id WHERE t.state='READY';
SELECT count(*) AS employer_visible FROM talent.eligible e
JOIN talent.index_tasks t ON t.publication_id=e.id WHERE t.state='READY';
SELECT action, count(*) FROM talent.events GROUP BY action;
```

If QUEUED persists, check worker flags and scheduler. If FAILED, verify the endpoint, model dimensions, timeouts and network path. After correcting the cause, retry only failed queue rows with the statement below. No source CVs are read by this operation.

```sql
UPDATE talent.index_tasks SET state='QUEUED', attempts=0, lease=NULL, available_at=now()
WHERE state='FAILED';
```

For an approved model revision change, pause workers and employer traffic, update the model label and endpoint together, then reset the existing queue rows in a maintenance window. This re-embeds only existing publications and confirmed jobs. Withdrawn publications have no rows.

```sql
UPDATE talent.index_tasks SET state='QUEUED', attempts=0, lease=NULL, available_at=now(),
    model=NULL, embedding=NULL;
```

Restart workers, confirm one model label and review bilingual searches before reopening. Pause new work by setting the worker flag false and restarting. For emergency shutdown block recruiter job and contact routes at ingress while preserving candidate withdrawal. Disable pilot flags after handling active grants. Keep additive schema and backups intact. Do not drop the vector extension or delete original files.

### Test evidence and scope

Run `mvn clean test -Dtest='Talent*Test'` on Java 21. To include the database test set TALENT_TEST_PORT to a disposable loopback PostgreSQL port with the vector extension preinstalled, an empty postgres database and local postgres test authentication. The test uses synthetic tables in a rolled-back transaction. Never use a production database. In Civify-fe run `pnpm exec tsc --noEmit`.

The pilot supports one owner per company, ten confirmed jobs and twenty invitations per rolling day, in-app invitations, and one published revision per account. The top 25 results rank by exact required-skill coverage and then vector similarity, retaining saved and invited rows. Scores describe listed skills only. Results are live. No automated hiring decisions or generative explanations. This is not full RAG. Cross-account identity review, multilingual skill aliases, multi-recruiter roles, independent host login, automated historical backfill, comprehensive redaction and retention automation are outside this pilot. Use synthetic data until privacy, model quality, permissions and infrastructure have been validated.
