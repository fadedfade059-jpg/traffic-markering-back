package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.it.BusinessTest;
import ru.trafficmarkering.repository.ModerationAssignmentRepository;
import ru.trafficmarkering.repository.ModeratorRepository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** Только чтение кандидата в PostgreSQL. Никаких задач скачивания, внешних запросов и отправок. */
@Transactional
class ModerationPrefetchBusinessTest extends BusinessTest {

    @Autowired private ModerationQueue queue;
    @Autowired private ModerationAssignmentRepository assignments;
    @Autowired private ModeratorRepository moderators;

    private final UUID campaign = UUID.randomUUID();
    private final long chat = ThreadLocalRandom.current().nextLong(1_000_000L, Long.MAX_VALUE);
    private long creator;
    private long manager;
    private long other;
    private long assignment;
    private UUID current;

    @BeforeEach
    void setUpQueue() {
        creator = user("CREATOR");
        jdbc.update("""
                insert into campaign (id, public_id, customer_id, title, description, rate_per_thousand_kopecks,
                                      budget_kopecks, status, created_at, updated_at)
                values (?, ?, ?, 'Тест очереди', 'Обзор', 15000, 1000000, 'ACTIVE', now(), now())
                """, campaign, key(), user("CUSTOMER"));
        manager = jdbc.queryForObject("""
                insert into moderator (username, telegram_id, chat_id, utc_offset, work_from, work_to)
                values (?, ?, ?, '+00:00', 0, 0) returning id
                """, Long.class, key(), chat, chat);
        other = jdbc.queryForObject("insert into moderator (username) values (?) returning id", Long.class, key());
        current = application(0);
        assignment = recordAssignment(current, manager, "ACTIVE", null);
    }

    @Test
    void sameHeadAsRealQueueWithoutAssigningOrChangingStatus() {
        UUID rejected = application(1);
        jdbc.update("update application set status = 'REJECTED' where id = ?", rejected);
        recordAssignment(application(2), other, "ACTIVE", null);
        recordAssignment(application(3), manager, "SKIPPED", null);
        recordAssignment(application(4), manager, "EXPIRED", null);
        UUID next = application(5);
        // Пропуск коллеги не мешает этому менеджеру. Без submitted_at используется created_at.
        recordAssignment(next, other, "SKIPPED", null);
        jdbc.update("update application set submitted_at = null where id = ?", next);
        application(6);

        assertThat(queue.nextCandidates(assignment, chat)).contains(candidate(next));
        assertThat(queue.nextCandidates(assignment, chat)).contains(candidate(next));
        assertThat(jdbc.queryForObject("""
                select count(*) from moderation_assignment where status = 'ACTIVE' and moderator_id = ?
                """, Long.class, manager)).isOne();
        assertThat(jdbc.queryForObject("""
                select count(*) from moderation_assignment where application_id = ? and moderator_id = ?
                """, Long.class, next, manager)).isZero();
        assertThat(jdbc.queryForObject("select status from application where id = ?", String.class, next))
                .isEqualTo("PENDING");
        assertThat(assignments.lockNextApplication(manager, Instant.now().minus(Duration.ofMinutes(30))))
                .contains(next);
    }

    @Test
    void cachedAndNonTikTokEntriesCountTowardsWindowButAreNeverFetched() {
        UUID head = application(1);
        UUID second = application(2);
        application(3);
        jdbc.update("update application set platform = 'INSTAGRAM' where id = ?", head);
        assertThat(queue.nextCandidates(assignment, chat)).containsExactly(candidate(second));
        jdbc.update("update application set platform = 'TIKTOK' where id = ?", head);
        assertThat(queue.nextCandidates(assignment, chat)).containsExactly(candidate(head), candidate(second));
        recordAssignment(head, other, "EXPIRED", "cached-video");
        assertThat(queue.nextCandidates(assignment, chat)).containsExactly(candidate(second));
        jdbc.update("update application set status = 'APPROVED' where id = ?", head);
        assertThat(queue.nextCandidates(assignment, chat)).contains(candidate(second));
    }

    @Test
    void requiresLiveDeliveredAssignmentAndAvailableRecipient() {
        UUID next = application(1);
        var recipient = moderators.findById(manager).orElseThrow();
        recipient.setPaused(true);
        assertThat(queue.nextCandidates(assignment, chat)).isEmpty();
        recipient.setPaused(false);
        recipient.setWorkFrom(null);
        assertThat(queue.nextCandidates(assignment, chat)).isEmpty();
        recipient.setWorkFrom(0);
        moderators.flush();
        assertThat(queue.nextCandidates(assignment, chat)).contains(candidate(next));
        jdbc.update("update moderation_assignment set message_id = null where id = ?", assignment);
        assertThat(queue.nextCandidates(assignment, chat)).isEmpty();
        jdbc.update("update moderation_assignment set message_id = 42, expires_at = now() - interval '1 minute' where id = ?",
                assignment);
        assertThat(queue.nextCandidates(assignment, chat)).isEmpty();
        jdbc.update("update moderation_assignment set expires_at = now() + interval '30 minutes' where id = ?", assignment);
        jdbc.update("update application set status = 'APPROVED' where id = ?", current);
        assertThat(queue.nextCandidates(assignment, chat)).isEmpty();
        jdbc.update("update application set status = 'PENDING' where id = ?", current);
        jdbc.update("update moderation_assignment set status = 'DECIDED', closed_at = now() where id = ?", assignment);
        assertThat(queue.nextCandidates(assignment, chat)).isEmpty();
    }

    @Test
    void lateVideoRequiresTheOriginalModeratorVersionAndMessage() {
        assertThat(assignments.canLoadVideo(assignment, chat, 0)).isTrue();
        assertThat(assignments.canLoadVideo(assignment, chat + 1, 0)).isFalse();
        jdbc.update("update moderation_assignment set message_id = 55 where id = ?", assignment);
        assertThat(assignments.canLoadVideo(assignment, chat, 55)).isTrue();
        assertThat(assignments.canLoadVideo(assignment, chat, 56)).isFalse();
        jdbc.update("update application set revision_count = 1 where id = ?", current);
        assertThat(assignments.canLoadVideo(assignment, chat, 55)).isFalse();
    }

    private long user(String role) {
        return jdbc.queryForObject("insert into users (username, name, role) values (?, 'Тест', ?) returning id",
                Long.class, uniqueEmail("prefetch"), role);
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private UUID application(int position) {
        UUID id = UUID.randomUUID();
        // Ставим свои записи раньше других тестовых данных. Вся фикстура откатывается после метода.
        var submitted = Timestamp.from(Instant.parse("1990-01-01T00:00:00Z").plusSeconds(position));
        jdbc.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_url, video_key,
                                         status, created_at, submitted_at, updated_at)
                values (?, ?, ?, ?, 'TIKTOK', ?, ?, 'PENDING', ?, ?, now())
                """, id, key(), campaign, creator, "https://www.tiktok.com/@demo/video/100000" + position,
                "test/" + id, submitted, submitted);
        return id;
    }

    private long recordAssignment(UUID app, long moderator, String status, String fileId) {
        return jdbc.queryForObject("""
                insert into moderation_assignment (application_id, application_public_id, moderator_id, status,
                        chat_id, message_id, assigned_at, expires_at, closed_at, video_file_id)
                select id, public_id, ?, ?, ?, 42, now(), now() + interval '30 minutes',
                       case when ? = 'ACTIVE' then null else now() end, ?
                from application where id = ? returning id
                """, Long.class, moderator, status, chat, status, fileId, app);
    }

    private ModerationVideoFetcher.Candidate candidate(UUID id) {
        return jdbc.queryForObject("select public_id, video_url from application where id = ?",
                (rs, row) -> new ModerationVideoFetcher.Candidate(rs.getString(1), rs.getString(2)), id);
    }
}
