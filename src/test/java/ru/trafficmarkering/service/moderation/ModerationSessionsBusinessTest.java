package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.it.BusinessTest;
import ru.trafficmarkering.repository.ModerationAssignmentRepository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Синтетическая очередь на PostgreSQL. Отправителей и скачивание не запускаем. */
class ModerationSessionsBusinessTest extends BusinessTest {

    @Autowired private ModerationSessions sessions;
    @Autowired private ModerationQueue queue;
    @Autowired private ModerationAssignmentRepository assignments;
    @Autowired private TransactionTemplate tx;
    @Autowired private jakarta.persistence.EntityManager em;

    private final long chat = ThreadLocalRandom.current().nextLong(1_000_000L, Long.MAX_VALUE - 1);
    private final UUID campaign = UUID.randomUUID();

    @Test
    @Transactional
    void returnClosesOnlyThisAssignmentAndNeverReusesAnEarlierRecording() {
        long manager = moderator(chat);
        createCampaign();
        UUID app = application(1);
        long card = assign(app, manager, chat);
        jdbc.update("update application set stats_recording_key='stats-recordings/demo.mp4' where id=?", app);
        jdbc.update("update moderation_assignment set video_file_id='same-video', stats_file_id='old-stats' where id=?", card);
        var pass = sessions.start(manager);
        focus(manager, app);
        assertThat(queue.openRevision(card, chat + 1, 42)).isFalse();
        assertThat(queue.openRevision(card, chat, 42)).isTrue();
        assertThat(queue.beginRevision(card, chat, 42, 43, "Покажите географию")).isTrue();
        assertThat(queue.requestRevision(card, chat, 43, null).done()).isTrue();
        em.flush();
        em.clear();
        assertThat(queue.requestRevision(card, chat, 43, null).done()).isFalse();
        assertThat(jdbc.queryForObject("select status from moderation_assignment where id=?", String.class, card))
                .isEqualTo("REVISION");
        assertThat(jdbc.queryForObject("select count(*) from application_revision where application_id=?", Long.class, app))
                .isOne();
        assertThat(sessions.status(manager).exhausted()).isTrue();
        assertThat(assignments.lockNextApplication(manager, cutoff())).isEmpty();
        assertThat(assignments.outdatedRecording(app, 0)).isTrue();
        // Состояние после успешного PUT отдельно проверяется с подменённым S3 в ApplicationRevisionBusinessTest.
        jdbc.update("update application set revision_requested_at=null, revision_reason=null, "
                + "stats_recording_key='revision-recordings/new.mp4' where id=?", app);
        assertThat(assignments.lockNextApplication(manager, cutoff())).isEmpty();
        assertThat(sessions.start(manager, pass.sessionId()).sessionId()).isNotEqualTo(pass.sessionId());
        focus(manager, app);
        var fresh = queue.claim(manager, Instant.now()).orElseThrow();
        assertThat(fresh.fileId()).isEqualTo("same-video");
        assertThat(fresh.statsFileId()).isNull();
        assertThat(fresh.statsUrl()).isNotBlank();
        assertThat(fresh.card().revisionCount()).isOne();
        assertThat(fresh.card().progress()).startsWith("Осталось 1 из ");
        assertThat(assignments.deliveryCancelled(fresh.assignmentId(), chat)).isFalse();
        assertThat(assignments.outdatedRecording(app, 1)).isFalse();
    }

    @Test
    @Transactional
    void ownCurrentAndWaitingOnlyWithoutReservingNewArrivalsOrReturnedRevisions() {
        long manager = moderator(chat);
        long colleague = moderator(chat + 1);
        createCampaign();
        UUID current = application(1);
        UUID busy = application(2);
        UUID waiting = application(3);
        UUID returned = application(4);
        UUID correcting = application(5);
        assign(current, manager, chat);
        assign(busy, colleague, chat + 1);
        revision(correcting);

        assertThat(sessions.status(manager).active()).isFalse();
        var first = sessions.start(manager, 0);
        assertThat(first.active()).isTrue();
        assertThat(first.sessionId()).isPositive();
        assertThat(first.remaining()).isEqualTo(first.total());
        assertThat(sessions.start(manager, first.sessionId())).isEqualTo(first);
        assertThat(items(manager)).containsExactlyInAnyOrder(current, waiting, returned);

        UUID later = application(0);
        assertThat(next(manager)).isEqualTo(waiting);
        long freeManager = moderator(chat + 2);
        assertThat(next(freeManager)).isEqualTo(later);
        assertThat(jdbc.queryForObject("select count(*) from moderation_assignment where application_id = ?",
                Long.class, waiting)).isZero();
        revision(returned);
        assertThat(sessions.status(manager).remaining()).isEqualTo(first.total() - 1);
        jdbc.update("update application set revision_requested_at = null, revision_reason = null where id in (?,?)",
                correcting, returned);
        assertThat(sessions.status(manager).remaining()).isEqualTo(first.total() - 1);
        assertThat(items(manager)).doesNotContain(later, correcting);
        jdbc.update("delete from application where id = ?", waiting);
        assertThat(sessions.status(manager).remaining()).isEqualTo(first.total() - 2);
        assertThat(assignments.lockNextApplication(manager, cutoff()).orElse(null)).isNotEqualTo(returned);
        assertThat(sessions.finish(manager, first.sessionId()).active()).isFalse();
        assertThat(next(manager)).isEqualTo(later);
        assertThat(sessions.start(manager, 0).sessionId()).isGreaterThan(first.sessionId());
        assertThat(items(manager)).contains(returned, correcting, later);
    }

    @Test
    @Transactional
    void skipsArePersonalAndAnExplicitNewPassOverridesCooldown() {
        long manager = moderator(chat);
        long colleague = moderator(chat + 1);
        createCampaign();
        UUID app = application(0);
        long active = assign(app, manager, chat);
        var first = sessions.start(manager);
        focus(manager, app);
        assertThat(sessions.status(manager).label()).isEqualTo("Осталось 1 из " + first.total());
        assertThat(sessions.markFinished(manager)).isFalse();
        assertThat(queue.skip(active, chat, 42, null).done()).isTrue();
        assignments.flush();
        assertThat(sessions.status(manager).exhausted()).isTrue();
        assertThat(assignments.lockNextApplication(manager, Instant.now().plusSeconds(60))).isEmpty();
        assertThat(next(colleague)).isEqualTo(app);
        assertThat(sessions.markFinished(manager)).isTrue();
        assertThat(sessions.markFinished(manager)).isFalse();
        assertThat(sessions.status(manager).label()).isEqualTo("Осталось 0 из " + first.total());
        assertThat(assignments.lockNextApplication(manager, cutoff())).isEmpty();
        assertThat(sessions.start(manager, 0).sessionId()).isEqualTo(first.sessionId());

        var second = sessions.start(manager, first.sessionId());
        assertThat(second.sessionId()).isGreaterThan(first.sessionId());
        assertThat(sessions.finish(manager, first.sessionId())).isEqualTo(second);
        assertThat(sessions.start(manager, first.sessionId())).isEqualTo(second);
        focus(manager, app);
        assertThat(next(manager)).isEqualTo(app);
        assertThat(sessions.finish(manager, second.sessionId()).sessionId()).isZero();
        assertThat(assignments.lockNextApplication(manager, cutoff()).orElse(null)).isNotEqualTo(app);
        assertThat(jdbc.queryForObject("select status from application where id = ?", String.class, app))
                .isEqualTo("PENDING");
    }

    @Test
    @Transactional
    void anotherModeratorCanTakeTheVideoWithoutPrematureCompletion() {
        long manager = moderator(chat);
        long colleague = moderator(chat + 1);
        createCampaign();
        UUID app = application(0);
        sessions.start(manager);
        focus(manager, app);
        long active = assign(app, colleague, chat + 1);
        assertThat(assignments.lockNextApplication(manager, cutoff())).isEmpty();
        assertThat(sessions.status(manager).remaining()).isOne();
        assertThat(sessions.markFinished(manager)).isFalse();
        jdbc.update("update moderation_assignment set status='SKIPPED', closed_at=now() where id=?", active);
        assertThat(next(manager)).isEqualTo(app);
        jdbc.update("update application set status='APPROVED' where id=?", app);
        assertThat(sessions.markFinished(manager)).isTrue();
        assertThat(sessions.status(manager).exhausted()).isTrue();
        jdbc.update("update moderator set enabled=false where id=?", manager);
        assertThat(sessions.finish(manager).active()).isFalse();
        assertThat(sessions.finish(manager).active()).isFalse();
        assertThat(sessions.start(manager).active()).isFalse();
    }

    @Test
    void concurrentCommandsAndRestartUseOnePersistedSnapshotAndOneFinalNotice() throws Exception {
        long manager = moderator(chat);
        try {
            var started = race(() -> sessions.start(manager, 0));
            assertThat(started.get(0)).isEqualTo(started.get(1));
            assertThat(started.get(0).sessionId()).isPositive();
            assertThat(new ModerationSessions(jdbc).status(manager)).isEqualTo(started.get(0));
            sessions.finish(manager);
            // Снимок был непустым, к моменту проверки его единственный отклик удалён.
            jdbc.update("insert into moderation_session (moderator_id, total) values (?, 1)", manager);
            jdbc.update("insert into moderation_session_item (moderator_id, application_id, revision_count) values (?, ?, 0)",
                    manager, UUID.randomUUID());
            assertThat(race(() -> sessions.markFinished(manager))).containsExactlyInAnyOrder(true, false);
            assertThat(new ModerationSessions(jdbc).status(manager).exhausted()).isTrue();
            sessions.finish(manager);
            jdbc.update("insert into moderation_session (moderator_id) values (?)", manager);
            assertThat(sessions.markFinished(manager)).isFalse();
            assertThat(sessions.status(manager).label()).isEqualTo("Осталось 0 из 0");
        } finally {
            jdbc.update("delete from moderator where id = ?", manager);
        }
    }

    @Test
    void transactionLockAndRollbackProtectTheCurrentPass() throws Exception {
        long manager = moderator(chat);
        UUID app = UUID.randomUUID();
        try (var worker = Executors.newSingleThreadExecutor()) {
            jdbc.update("insert into moderation_session (moderator_id, total) values (?, 1)", manager);
            jdbc.update("insert into moderation_session_item (moderator_id, application_id, revision_count) values (?, ?, 0)",
                    manager, app);
            tx.executeWithoutResult(status -> {
                sessions.lockModerator(manager);
                var other = worker.submit(() -> jdbc.queryForList(
                        "select id from moderator where id = ? for update skip locked", Long.class, manager));
                try {
                    assertThat(other.get(5, TimeUnit.SECONDS)).isEmpty();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                sessions.skip(manager, app);
                status.setRollbackOnly();
            });
            assertThat(jdbc.queryForObject("select skipped from moderation_session_item where moderator_id=?",
                    Boolean.class, manager)).isFalse();
        } finally {
            jdbc.update("delete from moderator where id = ?", manager);
        }
    }

    private static <T> List<T> race(Callable<T> action) throws Exception {
        try (var workers = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            Callable<T> call = () -> {
                start.await();
                return action.call();
            };
            var first = workers.submit(call);
            var second = workers.submit(call);
            start.countDown();
            return List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
    }

    private Instant cutoff() {
        return Instant.now().minus(Duration.ofMinutes(30));
    }

    private UUID next(long manager) {
        return assignments.lockNextApplication(manager, cutoff()).orElseThrow();
    }

    private List<UUID> items(long manager) {
        return jdbc.queryForList("""
                select a.id from moderation_session_item i join application a on i.application_id = a.id
                where i.moderator_id = ? and a.campaign_id = ?
                """, UUID.class, manager, campaign);
    }

    // Убираем из личного прохода другие фикстуры общей тестовой базы, сами отклики не меняем.
    private void focus(long manager, UUID app) {
        jdbc.update("update moderation_session_item set skipped=true where moderator_id=? and application_id<>?",
                manager, app);
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private long moderator(long telegramId) {
        return jdbc.queryForObject("""
                insert into moderator (username, telegram_id, chat_id, utc_offset, work_from, work_to)
                values (?, ?, ?, '+00:00', 0, 0) returning id
                """, Long.class, key(), telegramId, telegramId);
    }

    private long user(String role) {
        return jdbc.queryForObject("insert into users (username, name, role) values (?, 'Тест', ?) returning id",
                Long.class, uniqueEmail("session"), role);
    }

    private void createCampaign() {
        jdbc.update("""
                insert into campaign (id, public_id, customer_id, title, description, rate_per_thousand_kopecks,
                                      budget_kopecks, status, created_at, updated_at)
                values (?, ?, ?, 'Тест прохода', 'Обзор', 15000, 1000000, 'ACTIVE', now(), now())
                """, campaign, key(), user("CUSTOMER"));
    }

    private UUID application(int position) {
        UUID app = UUID.randomUUID();
        var submitted = Timestamp.from(Instant.parse("1980-01-01T00:00:00Z").plusSeconds(position));
        jdbc.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_url, video_key,
                                         status, created_at, submitted_at, updated_at)
                values (?, ?, ?, ?, 'TIKTOK', ?, ?, 'PENDING', ?, ?, now())
                """, app, key(), campaign, user("CREATOR"), "https://www.tiktok.com/@demo/video/100000" + position,
                "test/" + app, submitted, submitted);
        return app;
    }

    private long assign(UUID app, long manager, long recipient) {
        return jdbc.queryForObject("""
                insert into moderation_assignment (application_id, application_public_id, moderator_id, status,
                        chat_id, message_id, assigned_at, expires_at)
                select id, public_id, ?, 'ACTIVE', ?, 42, now(), now() + interval '30 minutes'
                from application where id = ? returning id
                """, Long.class, manager, recipient, app);
    }

    private void revision(UUID id) {
        jdbc.update("""
                update application set revision_requested_at = now(), revision_count = 1, revision_reason = 'Демо'
                where id = ?
                """, id);
    }
}
