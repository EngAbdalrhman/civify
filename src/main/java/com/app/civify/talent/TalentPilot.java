package com.app.civify.talent;

import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
@Transactional
@ConditionalOnProperty(prefix="civify.talent", name={"enabled","pilot"}, havingValue="true")
public class TalentPilot {
    private final JdbcTemplate db;

    public record Grant(@Positive int revision, @NotBlank String notice, boolean match, @NotBlank String country) {}
    private static final Set<String> COUNTRIES = Set.of(Locale.getISOCountries());
    public record Sharing(@NotNull UUID publication, @Positive int revision, @NotBlank String notice, boolean share) {}
    private static final String NOTICE = "talent-v2";
    public record Registration(@NotBlank @Size(max=120) String name,
            @jakarta.validation.constraints.Pattern(regexp="https://[A-Za-z0-9.-]+\\.[a-zA-Z]{2,}/?")
            @NotNull @Size(max=255) String website, @NotBlank String country) {}
    public record Criteria(@NotBlank @Size(max=120) String title,
            @NotBlank @Size(max=1500) String description, @NotBlank @Size(max=400) String skills) {}
    public record Decision(@NotNull UUID company, boolean verify, String country) {}
    public record Action(@NotNull UUID ref, @NotBlank String action) {}

    private static void require(boolean valid) {
        if (!valid) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }

    private static final int DAILY_SEARCHES = 300;

    // Candidate consent changes lock the account row to serialize with profile edits.
    // Employer reads only check status, so searches never block account updates.
    private void verifiedUser(long user) {
        verifiedUser(user, true);
    }

    private void verifiedUser(long user, boolean lock) {
        require(!db.queryForList("""
            SELECT id FROM users WHERE id=? AND status='ACTIVE' AND is_email_verified AND NOT is_deleted
            """ + (lock ? " FOR UPDATE" : ""), user).isEmpty());
    }

    private void event(long user, String action, UUID company, Integer revision) {
        db.update("INSERT INTO talent.events(actor,action,company_id,revision) VALUES (?,?,?,?)",
            user, action, company, revision);
    }

    public void publish(long user, Grant grant) {
        verifiedUser(user);
        require(NOTICE.equals(grant.notice()) && grant.match() && COUNTRIES.contains(grant.country()));
        require(!db.queryForList("""
            SELECT 1 FROM talent.profile_versions v WHERE user_id=? AND revision=? AND approved
            AND revision=(SELECT max(revision) FROM talent.profile_versions WHERE user_id=v.user_id)
            """, user, grant.revision()).isEmpty());
        // Legacy discovery-v1 grants authorize nothing. Replace them instead of
        // making the candidate clear them first.
        for (var legacy: db.queryForList("""
                DELETE FROM talent.publications WHERE user_id=? AND notice<>? RETURNING id,revision
                """,user,NOTICE))
            consent(user,"LEGACY_CLEAR",(UUID)legacy.get("id"),(int)legacy.get("revision"),null);
        UUID publication = UUID.randomUUID();
        require(db.update("""
            INSERT INTO talent.publications(id,user_id,revision,notice,country) VALUES (?,?,?,?,?)
            ON CONFLICT(user_id) DO NOTHING
            """, publication,user,grant.revision(),grant.notice(),grant.country()) == 1);
        db.update("INSERT INTO talent.index_tasks(id,publication_id) VALUES (?,?)", UUID.randomUUID(),publication);
        consent(user,"MATCH_OPT_IN",publication,grant.revision(),null);
    }

    // Apply a newer approved revision to the active publication. The request is the
    // candidate's confirmation for the new text; sharing and invitations are kept.
    public void update(long user, Grant grant) {
        verifiedUser(user);
        require(NOTICE.equals(grant.notice()) && grant.match());
        require(!db.queryForList("""
            SELECT 1 FROM talent.profile_versions v WHERE user_id=? AND revision=? AND approved
            AND revision=(SELECT max(revision) FROM talent.profile_versions WHERE user_id=v.user_id)
            """, user, grant.revision()).isEmpty());
        var updated = db.queryForList("""
            UPDATE talent.publications SET revision=? WHERE user_id=? AND notice=? AND country=? AND revision<>?
            RETURNING id,shared_at IS NOT NULL AS shared
            """,grant.revision(),user,NOTICE,grant.country(),grant.revision());
        require(updated.size()==1);
        UUID publication=(UUID)updated.getFirst().get("id");
        db.update("""
            UPDATE talent.index_tasks SET state='QUEUED',embedding=NULL,model=NULL,lease=NULL,attempts=0,
                available_at=now() WHERE publication_id=?
            """,publication);
        consent(user,"MATCH_UPDATE",publication,grant.revision(),null);
        if (Boolean.TRUE.equals(updated.getFirst().get("shared")))
            consent(user,"SHARE_UPDATE",publication,grant.revision(),null);
    }

    private void consent(long user,String action,UUID ref,int revision,UUID company) {
        db.update("""
            INSERT INTO talent.events(actor,action,reference_id,revision,notice,company_id)
            VALUES (?,?,?,?,?,?)
            """,user,action,ref,revision,NOTICE,company);
    }

    public void share(long user, Sharing request) {
        verifiedUser(user);
        require(request.share() && NOTICE.equals(request.notice()));
        require(db.update("""
            UPDATE talent.publications SET shared_at=now()
            WHERE user_id=? AND id=? AND revision=? AND shared_at IS NULL
              AND id IN (SELECT id FROM talent.matchable)
            """,user,request.publication(),request.revision())==1);
        consent(user,"SHARE_OPT_IN",request.publication(),request.revision(),null);
    }

    public void hide(long user) {
        db.queryForList("SELECT id FROM users WHERE id=? FOR UPDATE",user);
        var grants=db.queryForList("""
            UPDATE talent.publications SET shared_at=NULL WHERE user_id=? AND shared_at IS NOT NULL
            RETURNING id,revision
            """,user);
        for (var grant: grants) {
            UUID id=(UUID)grant.get("id");
            db.update("DELETE FROM talent.contacts WHERE publication_id=?",id);
            consent(user,"SHARE_WITHDRAW",id,(int)grant.get("revision"),null);
        }
    }

    public void withdraw(long user, boolean erase) {
        db.queryForList("SELECT id FROM users WHERE id=? FOR UPDATE",user);
        hide(user);
        for (var grant: db.queryForList("DELETE FROM talent.publications WHERE user_id=? RETURNING id,revision,notice",user)) {
            consent(user,NOTICE.equals(grant.get("notice")) ? "MATCH_WITHDRAW" : "LEGACY_CLEAR",
                    (UUID)grant.get("id"),(int)grant.get("revision"),null);
        }
        if (erase) db.update("DELETE FROM talent.profile_versions WHERE user_id=?",user);
        event(user,erase ? "DELETE_PROFILE" : "WITHDRAW",null,null);
    }

    public void register(long user, Registration r) {
        verifiedUser(user);
        require(COUNTRIES.contains(r.country()));
        UUID id = UUID.randomUUID();
        require(db.update("""
            INSERT INTO talent.companies(id,owner_id,name,website,country) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
            """,id,user,r.name().strip(),r.website(),r.country()) == 1);
        event(user,"REGISTER",id,null);
    }

    public List<Map<String,Object>> companies() {
        return db.queryForList("""
            SELECT c.id,c.name,c.website,c.state,u.email,c.country FROM talent.companies c
            JOIN users u ON u.id=c.owner_id ORDER BY c.created_at DESC
            """);
    }

    public void decide(long admin, Decision d) {
        String state = d.verify() ? "VERIFIED" : "SUSPENDED";
        if (d.verify()) {
            require(d.country()!=null && COUNTRIES.contains(d.country()));
            // The admin may correct a self-declared country. Contacts in another
            // country lose their basis and are withdrawn (the trigger notifies).
            require(db.update("""
                UPDATE talent.companies SET state='VERIFIED',country=? WHERE id=? AND owner_id<>?
                """,d.country(),d.company(),admin)==1);
            db.update("""
                DELETE FROM talent.contacts a USING talent.jobs j,talent.publications p
                WHERE a.job_id=j.id AND j.company_id=? AND p.id=a.publication_id AND p.country<>?
                """,d.company(),d.country());
        } else require(db.update("UPDATE talent.companies SET state='SUSPENDED' WHERE id=? AND owner_id<>?",
            d.company(),admin) == 1);
        event(admin,state,d.company(),null);
    }

    private UUID company(long owner) {
        return company(owner, true);
    }

    // Lock the company row only where quotas are counted.
    private UUID company(long owner, boolean lock) {
        verifiedUser(owner, false);
        return db.query("SELECT id FROM talent.companies WHERE owner_id=? AND state='VERIFIED' AND country IS NOT NULL"
                + (lock ? " FOR UPDATE" : ""),
            (rs,n) -> rs.getObject(1,UUID.class),owner).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    public UUID createJob(long user, Criteria job) {
        UUID company = company(user);
        require(db.queryForObject("""
            SELECT count(*) FROM talent.jobs WHERE company_id=? AND created_at>now()-interval '1 day'
            """,Integer.class,company)<10);
        require(!terms(job.skills()).isEmpty());
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO talent.jobs(id,company_id,title,description,skills) VALUES (?,?,?,?,?)",
            id,company,job.title(),job.description(),job.skills());
        db.update("INSERT INTO talent.index_tasks(id,job_id) VALUES (?,?)",UUID.randomUUID(),id);
        event(user,"CONFIRM_JOB",company,null);
        return id;
    }

    public Map<String,Object> dashboard(long user) {
        var companies = db.queryForList("SELECT name,state,country FROM talent.companies WHERE owner_id=?",user);
        var publication = db.queryForList("""
            SELECT p.id,p.revision,t.state,p.notice,p.country,p.shared_at IS NOT NULL AS shared
            FROM talent.publications p JOIN talent.index_tasks t ON t.publication_id=p.id
            WHERE p.user_id=?
            """,user);
        var jobs = db.queryForList("""
            SELECT j.id,j.title,j.skills,t.state FROM talent.jobs j JOIN talent.companies c ON j.company_id=c.id
            JOIN talent.index_tasks t ON t.job_id=j.id WHERE c.owner_id=? AND c.state='VERIFIED'
            ORDER BY j.created_at DESC LIMIT 50
            """,user);
        var invitations = db.queryForList("""
            SELECT a.ref,c.name,c.website,j.title,j.description,j.skills,a.response FROM talent.contacts a
            JOIN talent.eligible e ON a.publication_id=e.id JOIN talent.jobs j ON j.id=a.job_id
            JOIN talent.companies c ON c.id=j.company_id JOIN users u ON u.id=c.owner_id
            WHERE e.user_id=? AND c.country=e.country AND a.response IS NOT NULL AND (a.response='ACCEPTED' OR
                (c.state='VERIFIED' AND u.status='ACTIVE' AND NOT u.is_deleted AND u.is_email_verified))
            ORDER BY a.invited_at DESC
            """,user);
        var withdrawals = db.queryForList("""
            SELECT w.ref,w.scope FROM talent.withdrawals w JOIN talent.companies c ON c.id=w.company_id
            WHERE c.owner_id=? ORDER BY w.created_at DESC
            """,user);
        return Map.of("companies",companies,"publication",publication,"jobs",jobs,"invitations",invitations,
                "withdrawals",withdrawals,"countries",COUNTRIES);
    }

    // Private recommendations do not create a recruiter-visible contact.
    public List<Map<String,Object>> recommendations(long user) {
        return db.queryForList("""
            SELECT c.name,j.title,j.description,j.skills FROM talent.matchable m
            JOIN talent.index_tasks t ON t.publication_id=m.id
            JOIN talent.index_tasks q ON q.model=t.model AND q.state='READY'
            JOIN talent.jobs j ON j.id=q.job_id
            JOIN talent.companies c ON c.id=j.company_id
            JOIN users owner_account ON owner_account.id=c.owner_id
            WHERE m.user_id=? AND c.country=m.country AND t.state='READY' AND c.owner_id<>m.user_id AND c.state='VERIFIED'
              AND owner_account.status='ACTIVE' AND NOT owner_account.is_deleted AND owner_account.is_email_verified
            ORDER BY t.embedding::vector <=> q.embedding::vector, j.id LIMIT 10
            """,user);
    }

    static List<String> terms(String text) {
        return Stream.of(text.split("[,،;\\n]")).map(String::strip).filter(s -> !s.isEmpty())
            .map(s -> s.toLowerCase(Locale.ROOT)).distinct().toList();
    }

    public record Match(UUID ref,String title,String roles,String skills,boolean saved,String response,
                        String email,List<String> met,List<String> unknown,int coverage,double similarity) {}

    public List<Match> results(long user, UUID job) {
        UUID company = company(user, false);
        require(db.queryForObject("""
            SELECT count(*) FROM talent.events WHERE company_id=? AND action='SEARCH'
            AND created_at>now()-interval '1 day'
            """,Integer.class,company)<DAILY_SEARCHES);
        require(!db.queryForList("""
            SELECT 1 FROM talent.jobs j JOIN talent.index_tasks t ON t.job_id=j.id
            WHERE j.id=? AND j.company_id=? AND t.state='READY'
            """,job,company).isEmpty());
        // A separate opaque reference for each job. Recheck eligibility on every read.
        db.update("""
            INSERT INTO talent.contacts(ref,job_id,publication_id)
            SELECT gen_random_uuid(),q.job_id,e.id FROM talent.index_tasks q
            JOIN talent.index_tasks t ON t.model=q.model AND t.state='READY'
            JOIN talent.allowed_pairs e ON e.id=t.publication_id AND e.job_id=q.job_id
            JOIN talent.publications p ON p.id=e.id AND p.shared_at IS NOT NULL
            WHERE q.job_id=? AND e.user_id<>? FOR SHARE OF p ON CONFLICT DO NOTHING
            """,job,user);
        var matches = db.query("""
            SELECT a.ref,e.title,e.roles,e.skills,a.saved,a.response,j.skills AS required,
                CASE WHEN a.response='ACCEPTED' AND a.email_digest=sha256(convert_to(u.email,'UTF8')) THEN u.email END AS email,
                1-(t.embedding::vector <=> q.embedding::vector) AS similarity
            FROM talent.contacts a JOIN talent.allowed_pairs e ON e.id=a.publication_id AND e.job_id=a.job_id
            JOIN users u ON u.id=e.user_id
            JOIN talent.jobs j ON j.id=a.job_id
            JOIN talent.index_tasks t ON t.publication_id=e.id
            JOIN talent.index_tasks q ON q.job_id=j.id AND t.model=q.model
            WHERE j.id=? AND j.company_id=? AND t.state='READY' AND q.state='READY'
            """,(rs,n) -> {
                var skills = terms(rs.getString("skills"));
                var required = terms(rs.getString("required"));
                var met = required.stream().filter(skills::contains).toList();
                var unknown = required.stream().filter(s -> !skills.contains(s)).toList();
                return new Match(rs.getObject("ref",UUID.class),rs.getString("title"),rs.getString("roles"),
                    rs.getString("skills"),rs.getBoolean("saved"),rs.getString("response"),rs.getString("email"),
                    met,unknown,100*met.size()/required.size(),rs.getDouble("similarity"));
            },job,company);
        event(user,"SEARCH",company,null);
        var ranked = matches.stream().sorted(Comparator.comparingInt(Match::coverage).reversed()
            .thenComparing(Comparator.comparingDouble(Match::similarity).reversed()).thenComparing(Match::ref))
            .toList();
        // Preserve saved and invited candidates when a new candidate enters the top 25.
        return Stream.concat(ranked.stream().limit(25),
            ranked.stream().skip(25).filter(m -> m.saved() || m.response()!=null)).toList();
    }

    public void act(long user, Action request) {
        UUID company = company(user);
        String update = switch(request.action()) {
            case "SAVE" -> "saved=true";
            case "REMOVE" -> "saved=false";
            case "INVITE" -> "response='PENDING',invited_at=now(),saved=true";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        };
        boolean invite = request.action().equals("INVITE");
        if (invite) require(db.queryForObject("""
            SELECT count(*) FROM talent.events WHERE company_id=? AND action='INVITE'
            AND created_at>now()-interval '1 day'
            """,Integer.class,company)<20);
        require(db.update("UPDATE talent.contacts a SET "+update+"""
             FROM talent.allowed_pairs e
             WHERE a.job_id=e.job_id AND e.id=a.publication_id AND e.company_id=? AND a.ref=?
               AND (NOT ? OR a.response IS NULL)
            """,company,request.ref(),invite)==1);
        event(user,request.action(),company,null);
    }

    public void respond(long user, Action request) {
        require(Set.of("ACCEPTED","DECLINED","REVOKED").contains(request.action()));
        String expected = request.action().equals("REVOKED") ? "ACCEPTED" : "PENDING";
        var companies = db.query("""
            UPDATE talent.contacts a SET response=?,email_digest=CASE WHEN ?='ACCEPTED'
                THEN sha256(convert_to(u.email,'UTF8')) END
            FROM talent.jobs j,talent.publications p,users u
            WHERE a.ref=? AND a.response=? AND a.job_id=j.id AND p.id=a.publication_id AND p.user_id=? AND u.id=p.user_id
              AND (?='REVOKED' OR EXISTS (SELECT 1 FROM talent.allowed_pairs e WHERE e.id=p.id AND e.job_id=j.id))
            RETURNING j.company_id,p.revision
            """,(rs,n) -> Map.entry(rs.getObject(1,UUID.class),rs.getInt(2)),request.action(),request.action(),
                request.ref(),expected,user,request.action());
        require(companies.size()==1);
        consent(user,request.action(),request.ref(),companies.getFirst().getValue(),companies.getFirst().getKey());
    }
}
