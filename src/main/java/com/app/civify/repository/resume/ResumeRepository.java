package com.app.civify.repository.resume;

import com.app.civify.entity.resume.Resume;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ResumeRepository extends JpaRepository<Resume, String> {

    interface TalentChoice {
        String getId();
        String getTitle();
        java.time.LocalDateTime getUpdatedAt();
    }

    List<TalentChoice> findAllByUserIdOrderByUpdatedAtDesc(Long userId);

    List<Resume> findByUserId(Long userId);

    //    @Query("select r from Resume r where r.user.id = :userId and r.isDeleted != true")
    Optional<Resume> findByIdAndUserId(String id, Long userId);

    long countByUserId(Long userId);
}
