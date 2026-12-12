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

    public record Grant(@Positive int revision, @NotBlank String notice) {}
    public record Registration(@NotBlank @Size(max=120) String name,
            @jakarta.validation.constraints.Pattern(regexp="https://[A-Za-z0-9.-]+\\.[a-zA-Z]{2,}/?")
            @NotNull @Size(max=255) String website) {}
    public record Criteria(@NotBlank @Size(max=120) String title,
            @NotBlank @Size(max=1500) String description, @NotBlank @Size(max=400) String skills) {}
    public record Decision(@NotNull UUID company, boolean verify) {}
    public record Action(@NotNull UUID ref, @NotBlank String action) {}

    private static void require(boolean valid) {
        if (!valid) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }

    private void verifiedUser(long user) {
        require(!db.queryForList("""
            SELECT id FROM users WHERE id=? AND status='ACTIVE' AND is_email_verified AND NOT is_deleted FOR UPDATE
            """, user).isEmpty());
    }

    private void event(long user, String action, UUID company, Integer revision) {
        db.update("INSERT INTO talent.events(actor,action,company_id,revision) VALUES (?,?,?,?)",
            user, action, company, revision);
    }

    public void publish(long user, Grant grant) {
        verifiedUser(user);
        require("discovery-v1".equals(grant.notice()));
        require(!db.queryForList("""
            SELECT 1 FROM talent.profile_versions v WHERE user_id=? AND revision=? AND approved
            AND revision=(SELECT max(revision) FROM talent.profile_versions WHERE user_id=v.user_id)
            """, user, grant.revision()).isEmpty());
        UUID publication = UUID.randomUUID();
        require(db.update("""
            INSERT INTO talent.publications(id,user_id,revision,notice) VALUES (?,?,?,?)
            ON CONFLICT(user_id) DO NOTHING
            """, publication,user,grant.revision(),grant.notice()) == 1);
        db.update("INSERT INTO talent.index_tasks(id,publication_id) VALUES (?,?)", UUID.randomUUID(),publication);
        event(user,"GRANT_V1",null,grant.revision());
    }

    public void withdraw(long user, boolean erase) {
        db.queryForList("SELECT id FROM users WHERE id=? FOR UPDATE",user);
        db.update("DELETE FROM talent.publications WHERE user_id=?",user);
        if (erase) db.update("DELETE FROM talent.profile_versions WHERE user_id=?",user);
        event(user,erase ? "DELETE_PROFILE" : "WITHDRAW",null,null);
    }

    public void register(long user, Registration r) {
        verifiedUser(user);
        UUID id = UUID.randomUUID();
        require(db.update("""
            INSERT INTO talent.companies(id,owner_id,name,website) VALUES (?,?,?,?) ON CONFLICT DO NOTHING
            """,id,user,r.name().strip(),r.website()) == 1);
        event(user,"REGISTER",id,null);
    }

    public List<Map<String,Object>> companies() {
        return db.queryForList("""
            SELECT c.id,c.name,c.website,c.state,u.email FROM talent.companies c
            JOIN users u ON u.id=c.owner_id ORDER BY c.created_at DESC
            """);
    }

    public void decide(long admin, Decision d) {
        String state = d.verify() ? "VERIFIED" : "SUSPENDED";
        require(db.update("UPDATE talent.companies SET state=? WHERE id=? AND owner_id<>?",
            state,d.company(),admin) == 1);
        event(admin,state,d.company(),null);
    }

    private UUID company(long owner) {
        verifiedUser(owner);
        return db.query("SELECT id FROM talent.companies WHERE owner_id=? AND state='VERIFIED' FOR UPDATE",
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
        var companies = db.queryForList("SELECT name,state FROM talent.companies WHERE owner_id=?",user);
        var publication = db.queryForList("""
            SELECT p.revision,t.state FROM talent.publications p JOIN talent.index_tasks t ON t.publication_id=p.id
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
            WHERE e.user_id=? AND a.response IS NOT NULL AND (a.response='ACCEPTED' OR
                (c.state='VERIFIED' AND u.status='ACTIVE' AND NOT u.is_deleted AND u.is_email_verified))
            ORDER BY a.invited_at DESC
            """,user);
        return Map.of("companies",companies,"publication",publication,"jobs",jobs,"invitations",invitations);
    }

    static List<String> terms(String text) {
        return Stream.of(text.split("[,،;\\n]")).map(String::strip).filter(s -> !s.isEmpty())
            .map(s -> s.toLowerCase(Locale.ROOT)).distinct().toList();
    }

    public record Match(UUID ref,String title,String roles,String skills,boolean saved,String response,
                        String email,List<String> met,List<String> unknown,int coverage,double similarity) {}

    public List<Match> results(long user, UUID job) {
        UUID company = company(user);
        require(!db.queryForList("""
            SELECT 1 FROM talent.jobs j JOIN talent.index_tasks t ON t.job_id=j.id
            WHERE j.id=? AND j.company_id=? AND t.state='READY'
            """,job,company).isEmpty());
        // A separate opaque reference for each job. Recheck eligibility on every read.
        db.update("""
            INSERT INTO talent.contacts(ref,job_id,publication_id)
            SELECT gen_random_uuid(),q.job_id,e.id FROM talent.index_tasks q
            JOIN talent.index_tasks t ON t.model=q.model AND t.state='READY'
            JOIN talent.eligible e ON e.id=t.publication_id
            WHERE q.job_id=? AND e.user_id<>? ON CONFLICT DO NOTHING
            """,job,user);
        var matches = db.query("""
            SELECT a.ref,e.title,e.roles,e.skills,a.saved,a.response,j.skills AS required,
                CASE WHEN a.response='ACCEPTED' THEN u.email END AS email,
                1-(t.embedding::vector <=> q.embedding::vector) AS similarity
            FROM talent.contacts a JOIN talent.eligible e ON e.id=a.publication_id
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
             FROM talent.jobs j,talent.eligible e
             WHERE a.job_id=j.id AND e.id=a.publication_id AND j.company_id=? AND a.ref=?
               AND (NOT ? OR a.response IS NULL)
            """,company,request.ref(),invite)==1);
        event(user,request.action(),company,null);
    }

    public void respond(long user, Action request) {
        require(Set.of("ACCEPTED","DECLINED","REVOKED").contains(request.action()));
        String expected = request.action().equals("REVOKED") ? "ACCEPTED" : "PENDING";
        var companies = db.query("""
            UPDATE talent.contacts a SET response=? FROM talent.jobs j,talent.companies c,talent.eligible e
            WHERE a.ref=? AND a.response=? AND a.job_id=j.id AND c.id=j.company_id
              AND (c.state='VERIFIED' OR ?='REVOKED') AND e.id=a.publication_id AND e.user_id=?
            RETURNING c.id
            """,(rs,n) -> rs.getObject(1,UUID.class),request.action(),request.ref(),expected,request.action(),user);
        require(companies.size()==1);
        event(user,request.action(),companies.getFirst(),null);
    }
}
