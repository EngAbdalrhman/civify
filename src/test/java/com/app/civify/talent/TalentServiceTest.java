package com.app.civify.talent;

import com.app.civify.dto.resume.ResumeData;
import com.app.civify.entity.resume.Resume;
import com.app.civify.repository.resume.ResumeRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TalentServiceTest {
    private final ResumeRepository resumes = mock(ResumeRepository.class);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final TalentService service = new TalentService(resumes, db);
    private final TalentService.Source source = new TalentService.Source("cv", LocalDateTime.now());

    @Test void previewsOnlyVisibleProfessionalFieldsWithoutWriting() {
        var data = new ResumeData();
        data.getPersonalInfo().setJobTitle("مهندس");
        data.getPersonalInfo().setEmail("private@example.test");
        var skills = new ResumeData.ResumeSection();
        skills.setType("skills");
        var item = new ResumeData.SectionItem();
        item.setTitle("Java");
        item.setTags(List.of("Java", "Node.js", "private@example.test", "+201234567890"));
        var hidden = new ResumeData.SectionItem();
        hidden.setTitle("Hidden");
        hidden.setVisible(false);
        skills.setItems(List.of(item, hidden));
        data.setSections(List.of(skills));
        when(resumes.findByIdAndUserId("cv", 1L)).thenReturn(Optional.of(
            Resume.builder().updatedAt(source.updatedAt()).data(data).build()));
        var expected = new TalentService.Facts("مهندس", "Java, Node.js", "");
        assertEquals(expected, service.preview(1, source));
        assertEquals(expected, service.preview(1, source));
        skills.setVisible(false);
        assertEquals("", service.preview(1, source).skills());
        verifyNoInteractions(db);
    }

    @Test void rejectsForeignDeletedAndStaleSources() {
        when(resumes.findByIdAndUserId("cv", 1L)).thenReturn(Optional.of(
            Resume.builder().updatedAt(source.updatedAt().plusSeconds(1)).build()));
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.preview(2, source)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.preview(1, source)).getStatusCode().value());
        verifyNoInteractions(db);
    }

    @Test void rejectsEmptyImportsAndContactEdits() {
        assertThrows(ResponseStatusException.class, () -> TalentService.extract(new ResumeData()));
        var edit = new TalentService.Edit(0, new TalentService.Facts("Developer", "me@example.test", ""), null);
        assertThrows(ResponseStatusException.class, () -> service.save(1, edit));
        verifyNoInteractions(db);
    }

    @Test void savesDraftAndApprovesOnlyTheReviewedVersion() {
        var facts = new TalentService.Facts("Developer", "Java", "");
        when(db.update(anyString(), any(Object[].class))).thenReturn(1);
        var draft = service.save(1, new TalentService.Edit(0, facts, null));
        assertFalse(draft.approved());
        assertEquals(1, draft.revision());
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<TalentService.Version>>any(), eq(1L)))
            .thenReturn(List.of(draft));
        assertThrows(ResponseStatusException.class, () -> service.approve(1, new TalentService.Approval(2)));
        var approved = service.approve(1, new TalentService.Approval(1));
        assertTrue(approved.approved());
        assertEquals(2, approved.revision());
        assertEquals(facts, approved.facts());
        verifyNoInteractions(resumes);
    }

    @Test void staleWriteCannotOverwriteHistory() {
        var edit = new TalentService.Edit(2, new TalentService.Facts("Developer", "", ""), null);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.save(1, edit)).getStatusCode().value());
    }
}
