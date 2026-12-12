package com.app.civify.talent;

import com.app.civify.dto.resume.ResumeData;
import com.app.civify.repository.resume.ResumeRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "civify.talent.enabled", havingValue = "true")
@Transactional(readOnly = true)
public class TalentService {
    private final ResumeRepository resumes;
    private final JdbcTemplate db;

    public record Source(@NotBlank @Size(max=255) String id, @NotNull LocalDateTime updatedAt) {}
    public record Facts(@NotBlank @Size(max=160) String title,
                        @NotNull @Size(max=1500) String skills,
                        @NotNull @Size(max=1500) String roles) {}
    public record Version(int revision, Facts facts, Source source, boolean approved) {}
    public record Profile(List<ResumeRepository.TalentChoice> choices, Version current) {}
    public record Edit(@PositiveOrZero int revision, @Valid @NotNull Facts facts, @Valid Source source) {}
    public record Approval(@Positive int revision) {}

    public Profile get(long user) {
        return new Profile(resumes.findAllByUserIdOrderByUpdatedAtDesc(user), latest(user).orElse(null));
    }

    private Optional<Version> latest(long user) {
        return db.query("""
            SELECT * FROM talent.profile_versions WHERE user_id = ? ORDER BY revision DESC LIMIT 1
            """, (rs, n) -> new Version(rs.getInt("revision"),
                new Facts(rs.getString("title"), rs.getString("skills"), rs.getString("roles")),
                rs.getString("source_resume_id") == null ? null :
                    new Source(rs.getString("source_resume_id"), rs.getObject("source_updated_at", LocalDateTime.class)),
                rs.getBoolean("approved")), user).stream().findFirst();
    }

    // Preview is read-only. Switching CVs never overwrites a draft.
    public Facts preview(long user, Source source) {
        var resume = resumes.findByIdAndUserId(source.id(), user)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!source.updatedAt().equals(resume.getUpdatedAt())) throw conflict();
        return extract(resume.getData());
    }

    private static final Pattern CONTACT = Pattern.compile(
        "(?iu)@|https?://|www\\.|\\b[\\p{L}\\d-]+\\.(?:com|org|io|me|dev|eg)\\b|(?:\\p{Nd}[\\s().+-]*){7}|[<>]");

    private static String clean(String text) {
        return text == null || CONTACT.matcher(text).find() ? "" : text.strip();
    }

    static Facts extract(ResumeData data) {
        if (data == null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        var skills = new LinkedHashSet<String>();
        var roles = new LinkedHashSet<String>();
        if (data.getSections() != null) for (var section : data.getSections()) {
            if (section == null || !section.isVisible() || section.getItems() == null) continue;
            for (var item : section.getItems()) {
                if (item == null || !item.isVisible()) continue;
                if ("experience".equals(section.getType())) roles.add(clean(item.getTitle()));
                if ("skills".equals(section.getType())) {
                    skills.add(clean(item.getTitle()));
                    if (item.getTags() != null) item.getTags().forEach(tag -> skills.add(clean(tag)));
                }
            }
        }
        skills.remove("");
        roles.remove("");
        String title = data.getPersonalInfo() == null ? "" : clean(data.getPersonalInfo().getJobTitle());
        if (title.isEmpty() && roles.isEmpty() && skills.isEmpty())
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        return new Facts(title, String.join(", ", skills), String.join("\n", roles));
    }

    @Transactional
    public Version save(long user, Edit edit) {
        if (edit.source() != null) preview(user, edit.source());
        Facts f = edit.facts();
        for (String value : List.of(f.title(), f.skills(), f.roles())) {
            if (CONTACT.matcher(value).find()) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        return append(user, edit.revision(), f, edit.source(), false);
    }

    @Transactional
    public Version approve(long user, Approval request) {
        Version draft = latest(user).orElseThrow(TalentService::conflict);
        if (draft.revision() != request.revision() || draft.approved()) throw conflict();
        if (draft.source() != null) preview(user, draft.source());
        return append(user, draft.revision(), draft.facts(), draft.source(), true);
    }

    private Version append(long user, int expected, Facts facts, Source source, boolean approved) {
        // Serialize against publication. Withdrawal must be explicit before editing.
        db.queryForList("SELECT id FROM users WHERE id=? FOR UPDATE",user);
        if (!db.queryForList("SELECT id FROM talent.publications WHERE user_id=?",user).isEmpty()) throw conflict();
        int changed = db.update("""
            INSERT INTO talent.profile_versions
                (user_id, revision, title, skills, roles, source_resume_id, source_updated_at, approved)
            SELECT ?, ?, ?, ?, ?, ?, ?, ?
            WHERE (SELECT COALESCE(MAX(revision), 0) FROM talent.profile_versions WHERE user_id = ?) = ?
            ON CONFLICT (user_id, revision) DO NOTHING
            """, user, expected + 1, facts.title(), facts.skills(), facts.roles(),
            source == null ? null : source.id(), source == null ? null : source.updatedAt(), approved, user, expected);
        if (changed != 1) throw conflict();
        return new Version(expected + 1, facts, source, approved);
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
