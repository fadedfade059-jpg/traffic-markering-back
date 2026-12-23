package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.repository.ModerationAssignmentRepository;
import ru.trafficmarkering.service.moderation.ModerationQueue;
import ru.trafficmarkering.service.moderation.ModeratorRoster;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Модерация роликов: очередь админа на сайте, список менеджеров у супер-админа и решения менеджеров
 * из Telegram-бота. Бот в тестах без токена, поэтому в Telegram ничего не уходит: заявки заводятся
 * в базе напрямую, а решение менеджера — вызовом очереди, как это делает бот по нажатию кнопки.
 */
class ModerationBusinessTest extends BusinessTest {

    private static final String MODERATORS = "/api/superadmin/moderators";

    @Autowired
    private ModerationQueue queue;

    @Autowired
    private ModeratorRoster roster;

    @Autowired
    private ModerationAssignmentRepository assignments;

    @Test
    void creatorHistoryCountsDecisionsOnceAndOmitsCurrentVideo() {
        UUID current = pendingApplication("История автора");
        long creator = jdbc.queryForObject("select creator_id from application where id = ?", Long.class, current);
        jdbc.update("update application set status = 'APPROVED' where id = ?", current);
        for (String status : List.of("APPROVED", "COMPLETED", "REJECTED", "PENDING", "IN_PROGRESS", "REDUCED")) {
            boolean reduced = status.equals("REDUCED");
            jdbc.update("""
                    insert into application (id, public_id, campaign_id, creator_id, status, created_at, updated_at,
                                             payout_reduction_percent, payout_reduction_reason, platform, video_url, video_key)
                    select ?, ?, campaign_id, creator_id, ?, now(), now(), ?, ?, platform, video_url, gen_random_uuid()::text
                    from application where id = ?
                    """, UUID.randomUUID(), publicId(), reduced ? "COMPLETED" : status,
                    reduced ? 20 : null, reduced ? "Без звука" : null, current);
        }
        var counts = assignments.creatorHistory(creator, current);
        assertThat(counts.getApproved()).isEqualTo(2);
        assertThat(counts.getRejected()).isOne();
        assertThat(counts.getReduced()).isOne();
    }

    // ── данные ──────────────────────────────────────────────────────────────────

    /** Ролик на модерации: заказчик, активное объявление, креатор и его отклик в статусе PENDING */
    private UUID pendingApplication(String campaignTitle) {
        String customerEmail = uniqueEmail("mod-customer");
        register(customerEmail, "Заказчик", Role.CUSTOMER, null);
        String creatorEmail = uniqueEmail("mod-creator");
        register(creatorEmail, "Креатор Аня", Role.CREATOR, null);
        long customerId = userId(customerEmail);
        long creatorId = userId(creatorEmail);

        UUID campaign = UUID.randomUUID();
        jdbc.update("""
                insert into campaign (id, public_id, customer_id, title, description, rate_per_thousand_kopecks,
                                      budget_kopecks, status, created_at, updated_at)
                values (?, ?, ?, ?, 'Снять обзор продукта', 15000, 1000000, 'ACTIVE', now(), now())
                """, campaign, publicId(), customerId, campaignTitle);
        UUID application = UUID.randomUUID();
        jdbc.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_url, video_key,
                                         status, created_at, updated_at, submitted_at)
                values (?, ?, ?, ?, 'TIKTOK', ?, ?, 'PENDING', now(), now(), now())
                """, application, publicId(), campaign, creatorId,
                "https://www.tiktok.com/@anya/video/" + ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE),
                "it/" + application + ".mp4");
        return application;
    }

    private long userId(String email) {
        return jdbc.queryForObject("select id from users where username = ?", Long.class, email);
    }

    private static String publicId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
    }

    private static String uniqueUsername() {
        return "it_mod_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static long uniqueTelegramId() {
        return ThreadLocalRandom.current().nextLong(1_000_000L, Long.MAX_VALUE);
    }

    /** Менеджер в списке супер-админа, уже заходивший в бота */
    private long linkedModerator(String username, long telegramId) {
        putModerators(List.of("@" + username)).andExpect(status().isOk());
        assertThat(roster.access(telegramId, username, "Иван Петров", telegramId)).isPresent();
        return jdbc.queryForObject("select id from moderator where username = ?", Long.class, username);
    }

    /**
     * Заявка у менеджера, карточка в Telegram ещё не отправлена (message_id пуст) — правка сообщения не нужна.
     * chatId null — снятие заявки не шлёт менеджеру пояснение.
     */
    private long activeAssignment(UUID application, long moderatorId, Long chatId) {
        String publicId = jdbc.queryForObject("select public_id from application where id = ?", String.class, application);
        Instant now = Instant.now();
        return jdbc.queryForObject("""
                insert into moderation_assignment (application_id, application_public_id, moderator_id, status, chat_id,
                                                   assigned_at, expires_at)
                values (?, ?, ?, 'ACTIVE', ?, ?, ?) returning id
                """, Long.class, application, publicId, moderatorId, chatId,
                Timestamp.from(now), Timestamp.from(now.plus(Duration.ofMinutes(30))));
    }

    private String assignmentStatus(long id) {
        return jdbc.queryForObject("select status from moderation_assignment where id = ?", String.class, id);
    }

    private Resp putModerators(List<String> usernames) {
        return putAs(superAdmin(), Map.of("usernames", usernames), MODERATORS);
    }

    private static JsonNode moderator(JsonNode list, String username) {
        return StreamSupport.stream(list.path("moderators").spliterator(), false)
                .filter(m -> m.path("username").asText().equals(username))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет менеджера " + username + " в " + list));
    }

    // ── список менеджеров ───────────────────────────────────────────────────────

    @Test
    void superAdminManagesModeratorList() {
        String ivan = uniqueUsername();
        String maria = uniqueUsername();

        JsonNode list = read(putModerators(List.of("@" + ivan + ", https://t.me/" + maria)).andExpect(status().isOk()));

        assertThat(list.path("botEnabled").asBoolean()).isFalse();
        assertThat(list.path("holdMinutes").asInt()).isEqualTo(30);
        JsonNode first = moderator(list, ivan);
        assertThat(first.path("enabled").asBoolean()).isTrue();
        assertThat(first.path("linked").asBoolean()).isFalse();
        assertThat(first.path("active").asBoolean()).isTrue();
        assertThat(first.path("schedule").asText()).isEqualTo("часы не настроены");
        assertThat(moderator(list, maria).path("enabled").asBoolean()).isTrue();

        // Убрали из списка — запись остаётся ради истории, но выключена
        JsonNode shorter = read(putModerators(List.of(ivan)).andExpect(status().isOk()));
        assertThat(moderator(shorter, maria).path("enabled").asBoolean()).isFalse();

        // Админ делает менеджера неактивным и снова активным
        JsonNode paused = read(patchAs(superAdmin(), Map.of("active", false), MODERATORS + "/{u}", "@" + ivan)
                .andExpect(status().isOk()));
        assertThat(moderator(paused, ivan).path("active").asBoolean()).isFalse();
        JsonNode stillPaused = read(getAs(superAdmin(), MODERATORS).andExpect(status().isOk()));
        assertThat(moderator(stillPaused, ivan).path("active").asBoolean()).isFalse();
        patchAs(superAdmin(), Map.of("active", true), MODERATORS + "/{u}", ivan).andExpect(status().isOk());
        assertThat(moderator(read(getAs(superAdmin(), MODERATORS)), ivan).path("active").asBoolean()).isTrue();
    }

    @Test
    void moderatorListRejectsGarbageAndStrangers() {
        putModerators(List.of("@ok_moderator кириллица"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("кириллица")));
        patchAs(superAdmin(), Map.of("active", true), MODERATORS + "/{u}", uniqueUsername())
                .andExpect(status().isNotFound());
        getAs(customer(), MODERATORS).andExpect(status().isForbidden());
        getAs(staff(Role.ADMIN), MODERATORS).andExpect(status().isForbidden());
    }

    @Test
    void outsiderCannotTakeOverLinkedUsername() {
        String username = uniqueUsername();
        long owner = uniqueTelegramId();
        linkedModerator(username, owner);

        // другой Telegram-аккаунт с тем же ником в бота не пустят
        assertThat(roster.access(uniqueTelegramId(), username, "Самозванец", 1L)).isEmpty();
        // а владелец заходит по Telegram ID, даже сменив ник
        assertThat(roster.access(owner, "renamed_user", null, owner)).isPresent();
        JsonNode list = read(getAs(superAdmin(), MODERATORS));
        assertThat(moderator(list, username).path("linked").asBoolean()).isTrue();
        assertThat(moderator(list, username).path("displayName").asText()).isEqualTo("Иван Петров");
    }

    // ── решения менеджера из бота ───────────────────────────────────────────────

    @Test
    void customReasonFromBotRejectsApplication() {
        String username = uniqueUsername();
        long telegramId = uniqueTelegramId();
        long moderatorId = linkedModerator(username, telegramId);
        UUID application = pendingApplication("Кампания для отказа");
        long assignment = activeAssignment(application, moderatorId, telegramId);

        assertThat(assignments.deliveryCancelled(assignment, telegramId)).isFalse();
        assertThat(assignments.deliveryCancelled(assignment, uniqueTelegramId())).isTrue();
        // «Своя причина»: принимается только ответ на последний запрос бота.
        assertThat(queue.ownsActive(assignment, telegramId)).isTrue();
        assertThat(queue.beginRejection(assignment, telegramId, 50L)).isTrue();
        assertThat(queue.beginRejection(assignment, telegramId, 51L)).isTrue();
        assertThat(queue.rejectReply(assignment, telegramId, 50L, "Старый ответ").done()).isFalse();
        assertThat(queue.awaitingReason(telegramId)).contains(assignment);

        ModerationQueue.Outcome outcome = queue.rejectReply(assignment, telegramId, 51L, "Нет интеграции");
        assertThat(assignments.deliveryCancelled(assignment, telegramId)).isTrue();

        assertThat(outcome).isEqualTo(new ModerationQueue.Outcome(true, "Отклонено"));
        Map<String, Object> row = jdbc.queryForMap(
                "select status, rejection_reason, moderated_by_moderator from application where id = ?", application);
        assertThat(row.get("status")).isEqualTo("REJECTED");
        assertThat(row.get("rejection_reason")).isEqualTo("Нет интеграции");
        assertThat(((Number) row.get("moderated_by_moderator")).longValue()).isEqualTo(moderatorId);
        assertThat(assignmentStatus(assignment)).isEqualTo("DECIDED");
        assertThat(queue.awaitingReason(telegramId)).isEmpty();

        // повторное нажатие по закрытой заявке ничего не решает
        assertThat(queue.decide(assignment, telegramId, ApplicationStatus.APPROVED, null))
                .isEqualTo(new ModerationQueue.Outcome(false, "Заявка уже закрыта"));

        // журнал решений и счётчики у супер-админа
        JsonNode log = read(getAs(superAdmin(), MODERATORS + "/decisions?username=@" + username).andExpect(status().isOk()));
        assertThat(log).hasSize(1);
        assertThat(log.get(0).path("campaignTitle").asText()).isEqualTo("Кампания для отказа");
        assertThat(log.get(0).path("creatorName").asText()).isEqualTo("Креатор Аня");
        assertThat(log.get(0).path("decision").asText()).isEqualTo("REJECTED");
        assertThat(log.get(0).path("reason").asText()).isEqualTo("Нет интеграции");
        assertThat(log.get(0).path("applicationStatus").asText()).isEqualTo("REJECTED");
        assertThat(log.get(0).path("moderatorLabel").asText()).isEqualTo("@" + username + " (Иван Петров)");
        JsonNode all = read(getAs(superAdmin(), MODERATORS + "/decisions?limit=500").andExpect(status().isOk()));
        assertThat(all.findValuesAsText("id")).contains(String.valueOf(assignment));

        JsonNode me = moderator(read(getAs(superAdmin(), MODERATORS)), username);
        assertThat(me.path("rejected").asLong()).isEqualTo(1);
        assertThat(me.path("approved").asLong()).isZero();
        assertThat(me.path("decidedLastDay").asLong()).isEqualTo(1);
        assertThat(me.path("activeApplication").isNull()).isTrue();
        assertThat(roster.stats(moderatorId)).containsExactly(0, 1, 0, 1);
    }

    @Test
    void botApprovalStartsAccrualForApplication() {
        String username = uniqueUsername();
        long telegramId = uniqueTelegramId();
        long moderatorId = linkedModerator(username, telegramId);
        UUID application = pendingApplication("Кампания для одобрения");
        long assignment = activeAssignment(application, moderatorId, telegramId);

        JsonNode before = moderator(read(getAs(superAdmin(), MODERATORS)), username);
        assertThat(before.path("activeApplication").asText())
                .isEqualTo(jdbc.queryForObject("select public_id from application where id = ?", String.class, application));

        // чужой менеджер кнопку не нажмёт
        assertThat(queue.decide(assignment, uniqueTelegramId(), ApplicationStatus.APPROVED, null).done()).isFalse();
        assertThat(queue.decide(assignment, telegramId, ApplicationStatus.APPROVED, null))
                .isEqualTo(new ModerationQueue.Outcome(true, "Принято"));

        assertThat(jdbc.queryForObject("select status from application where id = ?", String.class, application))
                .isEqualTo("APPROVED");
        assertThat(assignmentStatus(assignment)).isEqualTo("DECIDED");
        assertThat(roster.stats(moderatorId)).containsExactly(1, 0, 0, 1);
    }

    @Test
    void reducedApprovalShowsRemainingMoneyAndTwoRoundsOfCreditsStayWithinBudget() {
        long telegramId = uniqueTelegramId();
        long manager = linkedModerator(uniqueUsername(), telegramId);
        UUID early = pendingApplication("Остаток бюджета");
        UUID campaign = jdbc.queryForObject("select campaign_id from application where id = ?", UUID.class, early);
        jdbc.update("update campaign set budget_kopecks = 20001 where id = ?", campaign);
        UUID late = UUID.randomUUID();
        jdbc.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_url, video_key,
                                         status, created_at, updated_at, submitted_at)
                select ?, ?, campaign_id, creator_id, platform, video_url, gen_random_uuid()::text,
                       'APPROVED', created_at + interval '1 second', now(), now()
                from application where id = ?
                """, late, publicId(), early);

        String views = "/api/tech/applications/{id}/views";
        String credit = "/api/tech/earnings/credit";
        // Старая работа одобрена семь дней назад. Оба исходных замера предшествуют одобрению.
        String approved = "update application set moderated_at = now() - interval '7 days' where id = ?";
        jdbc.update(approved, late);
        String age = "update application_view_snapshot set captured_at = captured_at - interval '8 days' "
                + "where application_id = ?";
        patchAs(SERVICE_TOKEN, Map.of("views", 2_000L), views, early).andExpect(status().isOk());
        patchAs(SERVICE_TOKEN, Map.of("views", 1_000L), views, late).andExpect(status().isOk());
        jdbc.update(age, late);
        postAs(SERVICE_TOKEN, null, credit).andExpect(status().isOk());

        long assignment = activeAssignment(early, manager, telegramId);
        assertThat(queue.beginReduction(assignment, telegramId, 31)).isTrue();
        var draft = queue.previewReduction(telegramId, 31, 32, 25, "Нет звука").orElseThrow();
        assertThat(draft.original()).isEqualTo(5_001L);
        assertThat(draft.reduced()).isEqualTo(3_750L);
        assertThat(queue.confirmReduction(assignment, telegramId, 32).done()).isTrue();
        assertThat(jdbc.queryForMap("""
                select accrued_kopecks, payout_reduction_prior_credits_kopecks from application where id = ?
                """, early)).containsEntry("accrued_kopecks", draft.reduced())
                .containsEntry("payout_reduction_prior_credits_kopecks", 15_000L);

        // Имитируем восстановление пропущенного исходного замера после резервирования первого ролика.
        patchAs(SERVICE_TOKEN, Map.of("views", 2_000L), views, late).andExpect(status().isOk());
        // Дозревшую сумму по второму ролику выдали до первого. Пересчёт не снижает первый повторно.
        jdbc.update(age, late);
        postAs(SERVICE_TOKEN, null, credit).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select credited_kopecks from application where id = ?", Long.class, late))
                .isEqualTo(16_251L);
        patchAs(SERVICE_TOKEN, Map.of("views", 2_000L), views, early).andExpect(status().isOk());
        jdbc.update(age, early);
        jdbc.update(approved, early);
        postAs(SERVICE_TOKEN, null, credit).andExpect(status().isOk());
        postAs(SERVICE_TOKEN, null, credit).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select credited_kopecks from application where id = ?", Long.class, early))
                .isEqualTo(draft.reduced());
        assertThat(jdbc.queryForObject("select sum(credited_kopecks) from application where campaign_id = ?",
                Long.class, campaign)).isEqualTo(20_001L);
    }

    @Test
    void reducedApprovalIsExplicitAuditedAndChargedOnlyOnce() {
        String username = uniqueUsername();
        long telegramId = uniqueTelegramId();
        long manager = linkedModerator(username, telegramId);
        UUID id = pendingApplication("Снижение");
        jdbc.update("update application set views = 1000, views_synced_at = now() where id = ?", id);
        long assignment = activeAssignment(id, manager, telegramId);
        assertThat(queue.beginReduction(assignment, uniqueTelegramId(), 31)).isFalse();
        assertThat(queue.beginReduction(assignment, telegramId, 31)).isTrue();
        assertThat(queue.previewReduction(telegramId, 30, 32, 20, "Причина")).isEmpty();
        assertThat(queue.previewReduction(telegramId, 31, 32, 20, "  ")).isEmpty();
        var draft = queue.previewReduction(telegramId, 31, 32, 20, "Нет звука").orElseThrow();
        assertThat(draft.original()).isEqualTo(15000);
        assertThat(draft.reduced()).isEqualTo(12000);
        assertThat(jdbc.queryForObject("select status from application where id = ?", String.class, id))
                .isEqualTo("PENDING");
        assertThat(queue.cancelReduction(assignment, telegramId, 32)).isTrue();
        assertThat(queue.confirmReduction(assignment, telegramId, 32).done()).isFalse();
        assertThat(queue.beginReduction(assignment, telegramId, 33)).isTrue();
        assertThat(queue.previewReduction(telegramId, 33, 34, 20, "Нет звука")).isPresent();
        assertThat(queue.confirmReduction(assignment, uniqueTelegramId(), 34).done()).isFalse();
        assertThat(queue.confirmReduction(assignment, telegramId, 32).done()).isFalse();
        assertThat(queue.confirmReduction(assignment, telegramId, 34).done()).isTrue();
        assertThat(queue.confirmReduction(assignment, telegramId, 34).done()).isFalse();
        Map<String, Object> row = jdbc.queryForMap("""
                select a.status, a.views, a.accrued_kopecks, a.payout_reduction_percent, a.payout_reduction_reason,
                       a.rejection_reason, c.spent_kopecks
                from application a join campaign c on c.id = a.campaign_id where a.id = ?
                """, id);
        assertThat(row).containsEntry("status", "APPROVED").containsEntry("views", 1000L)
                .containsEntry("accrued_kopecks", 12000L).containsEntry("spent_kopecks", 12000L)
                .containsEntry("payout_reduction_percent", 20).containsEntry("payout_reduction_reason", "Нет звука")
                .containsEntry("rejection_reason", null);
        JsonNode log = read(getAs(superAdmin(), MODERATORS + "/decisions?username=" + username)
                .andExpect(status().isOk())).get(0);
        assertThat(log.path("payoutReductionPercent").asInt()).isEqualTo(20);
        assertThat(log.path("reason").asText()).isEqualTo("Нет звука");
    }

    @Test
    void manualSkipGivesTheNextVideoToTheManagerAndReturnsTheFirstToOtherManagers() throws Exception {
        long chat = uniqueTelegramId();
        String username = uniqueUsername();
        long manager = linkedModerator(username, chat);
        long other = jdbc.queryForObject("insert into moderator (username) values (?) returning id",
                Long.class, uniqueUsername());
        UUID first = pendingApplication("Уступить коллеге");
        UUID next = pendingApplication("Проверить сейчас");
        // Ставим свои ролики первыми, не меняя существующие заявки общей тестовой базы.
        jdbc.update("update application set submitted_at = '2000-01-01' where id = ?", first);
        jdbc.update("update application set submitted_at = '2000-01-02' where id = ?", next);
        long id = activeAssignment(first, manager, chat);
        jdbc.update("update moderation_assignment set message_id = 42 where id = ?", id);
        assertThat(queue.beginRejection(id, chat, 43)).isTrue();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Boolean> skip = () -> {
                start.await();
                return queue.skip(id, chat, 42, null).done();
            };
            var one = executor.submit(skip);
            var two = executor.submit(skip);
            start.countDown();
            assertThat(List.of(one.get(), two.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(assignmentStatus(id)).isEqualTo("SKIPPED");
        assertThat(queue.awaitingReason(chat)).isEmpty();
        assertThat(queue.rejectReply(id, chat, 43, "Старый ответ").done()).isFalse();
        assertThat(queue.decide(id, chat, ApplicationStatus.APPROVED, null).done()).isFalse();
        assertThat(roster.stats(manager)).containsExactly(0, 0, 0, 0);
        assertThat(jdbc.queryForMap("select status, rejection_reason, moderated_by_moderator from application where id = ?", first))
                .containsEntry("status", "PENDING").containsEntry("rejection_reason", null)
                .containsEntry("moderated_by_moderator", null);
        Instant cutoff = Instant.now().minus(Duration.ofMinutes(30));
        assertThat(assignments.lockNextApplication(manager, cutoff)).contains(next);
        assertThat(assignments.lockNextApplication(other, cutoff)).contains(first);
        // Когда есть альтернатива, она важнее пропущенного даже после паузы.
        assertThat(assignments.lockNextApplication(manager, Instant.now().plusSeconds(1))).contains(next);
        jdbc.update("update application set status = 'APPROVED' where id in (?,?)", first, next);
    }

    @Test
    void siteDecisionWinsOverStaleBotButton() {
        String username = uniqueUsername();
        long telegramId = uniqueTelegramId();
        long moderatorId = linkedModerator(username, telegramId);
        UUID application = pendingApplication("Кампания для гонки");
        // Устаревшую кнопку нажимает настоящий получатель. Назначение без чата проверяется отдельно.
        long assignment = activeAssignment(application, moderatorId, telegramId);

        // админ успел одобрить на сайте
        patchAs(staff(Role.ADMIN), Map.of("status", "APPROVED"), "/api/admin/moderation/applications/{id}", application)
                .andExpect(status().isOk());

        ModerationQueue.Outcome outcome = queue.decide(assignment, telegramId, ApplicationStatus.REJECTED, "Поздно");

        assertThat(outcome.done()).isFalse();
        assertThat(outcome.toast()).startsWith("Отклик уже не ждёт модерации");
        Map<String, Object> row = jdbc.queryForMap(
                "select status, rejection_reason, moderated_by_moderator from application where id = ?", application);
        assertThat(row.get("status")).isEqualTo("APPROVED");
        assertThat(row.get("rejection_reason")).isNull();
        assertThat(row.get("moderated_by_moderator")).isNull();
        // заявка в боте не закрылась решением — её снимет диспетчер
        assertThat(assignmentStatus(assignment)).isEqualTo("ACTIVE");
        jdbc.update("update moderation_assignment set status = 'CANCELLED', closed_at = now() where id = ?", assignment);
    }

    @Test
    void missingRecipientCannotDecideOrRequestRevision() {
        long chat = uniqueTelegramId();
        long manager = linkedModerator(uniqueUsername(), chat);
        UUID app = pendingApplication("Заявка без чата");
        long assignment = activeAssignment(app, manager, null);
        try {
            assertThat(queue.decide(assignment, chat, ApplicationStatus.APPROVED, null).done()).isFalse();
            assertThat(queue.requestRevision(assignment, chat, 52, "Новая запись").done()).isFalse();
            assertThat(assignmentStatus(assignment)).isEqualTo("ACTIVE");
            assertThat(jdbc.queryForObject("select status from application where id=?", String.class, app))
                    .isEqualTo("PENDING");
        } finally {
            jdbc.update("update moderation_assignment set status='CANCELLED', closed_at=now() where id=?", assignment);
        }
    }

    @Test
    void removedModeratorReturnsAssignmentToQueue() {
        String username = uniqueUsername();
        long telegramId = uniqueTelegramId();
        long moderatorId = linkedModerator(username, telegramId);
        UUID application = pendingApplication("Кампания для снятия");
        long assignment = activeAssignment(application, moderatorId, null);
        assertThat(roster.waiting()).isGreaterThanOrEqualTo(0);

        JsonNode list = read(putModerators(List.of(uniqueUsername())).andExpect(status().isOk()));

        assertThat(moderator(list, username).path("enabled").asBoolean()).isFalse();
        assertThat(assignmentStatus(assignment)).isEqualTo("CANCELLED");
        // убранного менеджера бот больше не пускает
        assertThat(roster.access(telegramId, username, null, telegramId)).isEmpty();
        assertThat(queue.ownsActive(assignment, telegramId)).isFalse();
    }

    // ── очередь модерации админа на сайте ───────────────────────────────────────

    @Test
    void adminModeratesQueueOnSite() {
        String admin = staff(Role.ADMIN);
        UUID application = pendingApplication("Кампания на сайте");

        JsonNode queueBefore = read(getAs(admin, "/api/admin/moderation/applications").andExpect(status().isOk()));
        assertThat(queueBefore.findValuesAsText("id")).contains(application.toString());

        String url = "/api/admin/moderation/applications/{id}";
        patchAs(admin, Map.of("status", "REJECTED"), url, application)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Укажите причину отказа: её увидит креатор"));
        patchAs(admin, Map.of(), url, application)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Статус обязателен"));
        patchAs(admin, Map.of("status", "COMPLETED"), url, application)
                .andExpect(status().isBadRequest());
        patchAs(admin, Map.of("status", "APPROVED"), url, UUID.randomUUID())
                .andExpect(status().isNotFound());

        patchAs(admin, Map.of("status", "APPROVED"), url, application)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        JsonNode queueAfter = read(getAs(admin, "/api/admin/moderation/applications").andExpect(status().isOk()));
        assertThat(queueAfter.findValuesAsText("id")).doesNotContain(application.toString());
        patchAs(admin, Map.of("status", "REJECTED", "reason", "Передумали"), url, application)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Отклик уже не ждёт модерации")));
    }

    @Test
    void moderationQueueOnlyForAdmins() {
        getAs(creator(), "/api/admin/moderation/applications").andExpect(status().isForbidden());
        getAs(null, "/api/admin/moderation/applications").andExpect(status().is4xxClientError());
    }

    @Test
    void webhookIsClosedWhileBotIsNotConfigured() {
        call(post("/api/telegram/moderation/webhook"), null, Map.of("update_id", 1))
                .andExpect(status().isNotFound());
    }
}
