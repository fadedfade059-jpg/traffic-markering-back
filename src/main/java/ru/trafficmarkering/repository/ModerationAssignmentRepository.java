package ru.trafficmarkering.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import ru.trafficmarkering.model.moderation.ModerationAssignment;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ModerationAssignmentRepository extends JpaRepository<ModerationAssignment, Long> {

    List<ModerationAssignment> findByStatus(ModerationAssignment.Status status);

    @Query("SELECT m FROM ModerationAssignment m JOIN FETCH m.moderator "
            + "WHERE m.trialOwnerId = :owner ORDER BY m.id DESC")
    List<ModerationAssignment> trials(@Param("owner") Long owner, org.springframework.data.domain.Pageable pageable);

    @Query(value = """
            SELECT count(*) FILTER (WHERE decision = 'APPROVED' AND payout_reduction_percent IS NULL) AS approved,
                   count(*) FILTER (WHERE decision = 'REJECTED') AS rejected,
                   count(*) FILTER (WHERE decision = 'APPROVED' AND payout_reduction_percent IS NOT NULL) AS reduced
            FROM moderation_assignment WHERE trial_owner_id = :owner AND status = 'DECIDED' AND id <> :currentId
            """, nativeQuery = true)
    CreatorHistory trialHistory(@Param("owner") Long owner, @Param("currentId") Long currentId);

    /** Журнал решений, свежие сверху — для выборочной перепроверки */
    @Query("SELECT m FROM ModerationAssignment m JOIN FETCH m.moderator WHERE m.trialOwnerId IS NULL AND m.status = :status ORDER BY m.closedAt DESC")
    List<ModerationAssignment> findClosed(@Param("status") ModerationAssignment.Status status,
                                          org.springframework.data.domain.Pageable pageable);

    @Query("SELECT m FROM ModerationAssignment m JOIN FETCH m.moderator WHERE m.status = :status "
            + "AND m.trialOwnerId IS NULL AND m.moderator.username = :username ORDER BY m.closedAt DESC")
    List<ModerationAssignment> findClosedBy(@Param("status") ModerationAssignment.Status status,
                                            @Param("username") String username,
                                            org.springframework.data.domain.Pageable pageable);

    Optional<ModerationAssignment> findFirstByModeratorIdAndStatus(Long moderatorId, ModerationAssignment.Status status);

    boolean existsByModeratorIdAndStatus(Long moderatorId, ModerationAssignment.Status status);

    /** За время скачивания могли отозвать заявку, решить её на сайте или отключить получателя. */
    @Query(value = """
            SELECT NOT EXISTS (
                SELECT 1 FROM moderation_assignment ma
                JOIN moderator m ON m.id = ma.moderator_id
                LEFT JOIN application a ON a.id = ma.application_id
                WHERE ma.id = :id AND ma.status = 'ACTIVE' AND ma.message_id IS NULL
                  AND ma.chat_id = :chat AND m.enabled AND m.telegram_id = :chat AND m.chat_id = :chat
                  AND (ma.trial IS NOT NULL OR a.status = 'PENDING')
                  AND (a.brand_task_id IS NULL OR NOT EXISTS (
                      SELECT 1 FROM studio_profile sp JOIN campaign c ON c.id=a.campaign_id
                      WHERE sp.user_id IN (a.creator_id,c.customer_id) AND sp.telegram_id=:chat
                  ))
            )
            """, nativeQuery = true)
    boolean deliveryCancelled(@Param("id") long assignmentId, @Param("chat") long chat);

    /** Последний file_id ролика: повторная раздача уходит без скачивания */
    Optional<ModerationAssignment> findFirstByApplicationIdAndVideoFileIdNotNullOrderByIdDesc(UUID applicationId);

    Optional<ModerationAssignment> findFirstByApplicationIdAndStatsFileIdNotNullOrderByIdDesc(UUID applicationId);

    /**
     * Добровольный пропуск действует только для этого менеджера. Другим ролик доступен сразу.
     * Через одно окно проверки его можно назначить повторно, когда иных заявок нет.
     * SKIP LOCKED — два диспетчера (например, во время деплоя) не возьмут один ролик.
     */
    @Query(value = """
            SELECT a.id FROM application a
            CROSS JOIN LATERAL (
                SELECT count(*) AS attempts, max(m.closed_at) FILTER (WHERE m.status = 'SKIPPED') AS last_skip
                FROM moderation_assignment m
                WHERE m.application_id = a.id AND m.moderator_id = :moderatorId
            ) seen
            WHERE a.status = 'PENDING'
              AND (seen.last_skip IS NULL OR seen.last_skip <= :skipBefore)
              AND (a.brand_task_id IS NULL OR NOT EXISTS (
                  SELECT 1 FROM moderator reviewer JOIN studio_profile sp ON sp.telegram_id=reviewer.telegram_id
                  JOIN campaign c ON c.id=a.campaign_id
                  WHERE reviewer.id=:moderatorId AND sp.user_id IN (a.creator_id,c.customer_id)
              ))
              AND NOT EXISTS (SELECT 1 FROM moderation_assignment m
                              WHERE m.application_id = a.id AND m.status = 'ACTIVE')
            ORDER BY (seen.last_skip IS NOT NULL), seen.attempts, COALESCE(a.submitted_at, a.created_at), a.id
            LIMIT 1
            FOR UPDATE OF a SKIP LOCKED
            """, nativeQuery = true)
    Optional<UUID> lockNextApplication(@Param("moderatorId") Long moderatorId, @Param("skipBefore") Instant skipBefore);

    @Query(value = "SELECT count(*) FROM application a WHERE a.status = 'PENDING' AND NOT EXISTS "
            + "(SELECT 1 FROM moderation_assignment m WHERE m.application_id = a.id AND m.status = 'ACTIVE')",
            nativeQuery = true)
    long countWaiting();

    @Query("SELECT m.moderator.id AS moderatorId, m.status AS status, m.decision AS decision, count(m) AS total "
            + "FROM ModerationAssignment m WHERE m.trialOwnerId IS NULL AND m.closedAt >= :since "
            + "GROUP BY m.moderator.id, m.status, m.decision")
    List<ModeratorTally> tallySince(@Param("since") Instant since);

    @Query("SELECT count(m) FROM ModerationAssignment m WHERE m.trialOwnerId IS NULL "
            + "AND m.moderator.id = :moderatorId AND m.status IN :statuses AND m.closedAt >= :since")
    long countByModeratorIdAndStatusInAndClosedAtGreaterThanEqual(
            @Param("moderatorId") Long moderatorId, @Param("statuses") Collection<ModerationAssignment.Status> statuses,
            @Param("since") Instant since);

    /** Все офферы креатора, включая решения с сайта. Один ролик входит в одну категорию. */
    @Query(value = """
            SELECT count(*) FILTER (WHERE status IN ('APPROVED','COMPLETED')
                                          AND payout_reduction_percent IS NULL) AS approved,
                   count(*) FILTER (WHERE status = 'REJECTED') AS rejected,
                   count(*) FILTER (WHERE status IN ('APPROVED','COMPLETED')
                                          AND payout_reduction_percent IS NOT NULL) AS reduced
            FROM application WHERE creator_id = :creatorId AND id <> :currentId
            """, nativeQuery = true)
    CreatorHistory creatorHistory(@Param("creatorId") Long creatorId, @Param("currentId") UUID currentId);

    interface CreatorHistory {
        long getApproved();

        long getRejected();

        long getReduced();
    }

    interface ModeratorTally {
        Long getModeratorId();

        ModerationAssignment.Status getStatus();

        ru.trafficmarkering.model.application.ApplicationStatus getDecision();

        long getTotal();
    }
}
