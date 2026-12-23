package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.service.task.PlacementRetentionTask;
import ru.trafficmarkering.service.views.ViewCount;
import ru.trafficmarkering.service.views.ViewCountProvider;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Работа «ссылка и промокод»: креатор берёт оффер с надбавками, подаёт расчёт по снимку просмотров,
 * модератор и заказчик решают по ролику и по каждой надбавке, по концу срока размещения надбавки
 * засчитываются и вместе с базой уходят в кошелёк.
 */
class PlacementFlowBusinessTest extends CreatorFlowSupport {

    private static final String LINK_PROOF = "placement-proofs/link.png";
    private static final String PROMO_PROOF = "placement-proofs/promo.png";

    @Autowired
    private PlacementRetentionTask placementRetentionTask;

    @MockBean(name = "quotedShortsProvider")
    private ViewCountProvider quotedShortsProvider;

    @Test
    void linkAndPromoWorkIsPaidBaseFirstThenBonusesAfterRetention() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchSnapshotCampaign(customer, Map.of());
        Actor creator = newCreator();

        // Ролик сразу при отклике по такому объявлению не принимается: только через расчёт
        postAs(creator.token(), Map.of("campaignId", campaignId, "videoUrl", shortsUrl()), "/api/applications")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(startsWith("По этому объявлению ролик подаётся через расчёт")));

        JsonNode taken = postAs(creator.token(), Map.of("campaignId", campaignId, "withLink", true, "withPromo", true),
                "/api/applications").andExpect(status().isCreated()).json();
        UUID id = UUID.fromString(taken.get("id").asText());
        assertThat(taken.get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(taken.at("/placement/baseRatePerThousandKopecks").asLong()).isEqualTo(RATE);
        assertThat(taken.at("/placement/link/state").asText()).isEqualTo("PENDING");
        assertThat(taken.at("/placement/promo/state").asText()).isEqualTo("PENDING");

        // Пока работа не подана, вариант участия можно менять
        putAs(creator.token(), Map.of("withLink", false, "withPromo", true), "/api/applications/{id}/placements", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.link.state").value("NOT_SELECTED"));
        putAs(creator.token(), Map.of("withLink", true, "withPromo", true), "/api/applications/{id}/placements", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.link.state").value("PENDING"));
        putAs(newCreator().token(), Map.of("withLink", true, "withPromo", true),
                "/api/applications/{id}/placements", id).andExpect(status().isForbidden());

        // Расчёт снимает просмотры с площадки; счётчики площадок в тестах не настроены
        connectAccount(creator, "YOUTUBE_SHORTS", 5_000L);
        postAs(creator.token(), Map.of("videoUrl", shortsUrl()), "/api/applications/{id}/quote", id)
                .andExpect(status().isServiceUnavailable());
        // Пока нет расчёта с условиями оффера, одного ролика недостаточно.
        putVideo(id, "IN_PROGRESS");
        postAs(creator.token(), submitBody(-1L, true, true), "/api/applications/{id}/submit", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(startsWith("Расчёт устарел")));
        long snapshotId = quote(creator, id, 20_050L, null);

        postAs(creator.token(), submitBody(snapshotId, false, true), "/api/applications/{id}/submit", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(startsWith("Вариант участия изменился")));
        Map<String, Object> noPromoProof = submitBody(snapshotId, true, true);
        noPromoProof.remove("promoProofKey");
        postAs(creator.token(), noPromoProof, "/api/applications/{id}/submit", id)
                .andExpect(status().isBadRequest());
        Map<String, Object> noLinkProof = submitBody(snapshotId, true, true);
        noLinkProof.remove("linkProofKey");
        postAs(creator.token(), noLinkProof, "/api/applications/{id}/submit", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(startsWith("Ссылку в профиле автоматически не подтвердили")));
        Map<String, Object> noStats = submitBody(snapshotId, true, true);
        noStats.remove("statsRecordingKey");
        postAs(creator.token(), noStats, "/api/applications/{id}/submit", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(startsWith("Приложите запись экрана со статистикой")));
        Map<String, Object> foreignProof = submitBody(snapshotId, true, true);
        foreignProof.put("promoProofKey", "avatars/../secret.png");
        postAs(creator.token(), foreignProof, "/api/applications/{id}/submit", id)
                .andExpect(status().isBadRequest());

        JsonNode submitted = postAs(creator.token(), submitBody(snapshotId, true, true),
                "/api/applications/{id}/submit", id).andExpect(status().isOk()).json();
        assertThat(submitted.get("status").asText()).isEqualTo("PENDING");
        assertThat(submitted.get("comment").asText()).isEqualTo("Ролик вышел");
        assertThat(stringColumn("select stats_recording_key from application where id = ?", id))
                .isEqualTo("stats-recordings/stats.mp4");
        // Просмотры оплачиваются сотнями: 20 050 → 20 000
        assertThat(submitted.at("/placement/billingViews").asLong()).isEqualTo(20_000L);
        assertThat(submitted.at("/placement/retentionDays").asInt()).isEqualTo(7);
        assertThat(submitted.at("/placement/link/checkState").asText()).isEqualTo("UNKNOWN");
        putAs(creator.token(), Map.of("withLink", false, "withPromo", false), "/api/applications/{id}/placements", id)
                .andExpect(status().isConflict());

        // Ролик проверяет модератор площадки
        Actor admin = newStaff(Role.ADMIN);
        assertThat(queueIds(admin)).contains(id.toString());
        moderate(admin, id, "APPROVED", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        // Под бюджет занята полная ставка: (100 + 50 + 30) $ × 20 тыс. = 3 600 $
        assertThat(accrued(id)).isEqualTo(360_000L);
        // Надбавки ещё ждут решения — работа остаётся в очереди модерации
        assertThat(queueIds(admin)).contains(id.toString());

        Map<String, Object> verify = Map.of("decision", "VERIFIED");
        patchAs(customer.token(), verify, "/api/applications/{id}/placements/link/decision", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.link.state").value("VERIFIED"));
        patchAs(customer.token(), Map.of("decision", "REJECTED"), "/api/applications/{id}/placements/promo/decision", id)
                .andExpect(status().isBadRequest());
        patchAs(customer.token(), Map.of("decision", "REJECTED", "reason", "Комментарий не закреплён"),
                "/api/applications/{id}/placements/promo/decision", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.promo.state").value("REJECTED"));
        // Отказ по промокоду освобождает его долю бюджета: (100 + 50) × 20 = 3 000 $
        assertThat(accrued(id)).isEqualTo(300_000L);
        assertThat(longColumn("select count(*) from task where type = 'NOTIFICATION' and payload like ? "
                + "and payload like ?", "%" + creator.email() + "%", "%Надбавка не подтверждена%")).isEqualTo(1L);

        // Креатор исправляет закреп и прикладывает новое доказательство
        putAs(creator.token(), Map.of(), "/api/applications/{id}/placements/promo/proof", id)
                .andExpect(status().isBadRequest());
        putAs(creator.token(), Map.of("proofKey", "placement-proofs/promo-2.png", "proofUrl", "https://youtu.be/c"),
                "/api/applications/{id}/placements/promo/proof", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.promo.state").value("PENDING"));
        assertThat(accrued(id)).isEqualTo(360_000L);
        // Подтверждённую ссылку исправлять незачем
        putAs(creator.token(), Map.of("proofKey", LINK_PROOF), "/api/applications/{id}/placements/link/proof", id)
                .andExpect(status().isConflict());
        patchAs(admin.token(), verify, "/api/applications/{id}/placements/promo/decision", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.promo.state").value("VERIFIED"));
        assertThat(queueIds(admin)).doesNotContain(id.toString());

        // Автопроверка ссылки не подключена — состояние надбавки не меняется; чаще раза в минуту нельзя
        postAs(creator.token(), null, "/api/applications/{id}/placements/link/check", id)
                .andExpect(status().isTooManyRequests());
        jdbc.update("update application set link_checked_at = ? where id = ?", ago(Duration.ofMinutes(5)), id);
        postAs(creator.token(), null, "/api/applications/{id}/placements/link/check", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.link.state").value("VERIFIED"))
                .andExpect(jsonPath("$.placement.link.checkState").value("UNKNOWN"));
        postAs(newCreator().token(), null, "/api/applications/{id}/placements/link/check", id)
                .andExpect(status().isForbidden());

        // Снимок отлежал окно удержания: в кошелёк уходит только база — надбавки условные до конца срока
        ageApprovedWork(id, Duration.ofDays(8));
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(credited(id)).isEqualTo(200_000L);

        // Срок размещения закончился: шедулер засчитывает надбавки, они тоже уходят в кошелёк
        jdbc.update("update application set placement_retain_until = ? where id = ?", ago(Duration.ofHours(1)), id);
        placementRetentionTask.process();
        JsonNode finished = myApplication(creator, id);
        assertThat(finished.at("/placement/link/state").asText()).isEqualTo("EARNED");
        assertThat(finished.at("/placement/promo/state").asText()).isEqualTo("EARNED");
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(credited(id)).isEqualTo(360_000L);

        JsonNode wallet = getAs(creator.token(), "/api/earnings").andExpect(status().isOk()).json();
        assertThat(wallet.get("balanceKopecks").asLong()).isEqualTo(360_000L);
        assertThat(wallet.get("earnedKopecks").asLong()).isEqualTo(360_000L);
        assertThat(wallet.get("pendingKopecks").asLong()).isZero();
        // Засчитанную надбавку больше не пересматривают
        patchAs(admin.token(), verify, "/api/applications/{id}/placements/link/decision", id)
                .andExpect(status().isConflict());
    }

    @Test
    void creatorDeclinesBonusAndRejectedWorkTakesNoDecisions() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchSnapshotCampaign(customer, Map.of("maxRewardPerVideoKopecks", 50_000L));
        Actor creator = newCreator();
        UUID id = UUID.fromString(postAs(creator.token(), Map.of("campaignId", campaignId, "withPromo", true),
                "/api/applications").andExpect(status().isCreated()).json().get("id").asText());

        deleteAs(creator.token(), "/api/applications/{id}/placements/promo", id)
                .andExpect(status().isBadRequest());
        postAs(creator.token(), null, "/api/applications/{id}/placements/link/check", id)
                .andExpect(status().isConflict());
        connectAccount(creator, "YOUTUBE_SHORTS", null);
        Map<String, Object> body = submitBody(quote(creator, id, 9_999L, null), false, true);
        body.remove("linkProofKey");
        postAs(creator.token(), body, "/api/applications/{id}/submit", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.billingViews").value(9_900));

        // Заказчик одобряет ролик: 9 900 × 130 $ = 1 287 $, но потолок за ролик — 500 $
        decide(customer, id, "APPROVED", null).andExpect(status().isOk());
        assertThat(accrued(id)).isEqualTo(50_000L);

        // Решать по надбавкам может только заказчик объявления или модератор
        Actor stranger = fundedCustomer(1L);
        patchAs(stranger.token(), Map.of("decision", "VERIFIED"), "/api/applications/{id}/placements/promo/decision", id)
                .andExpect(status().isForbidden());
        patchAs(customer.token(), Map.of("decision", "PENDING"), "/api/applications/{id}/placements/promo/decision", id)
                .andExpect(status().isBadRequest());
        patchAs(customer.token(), Map.of("decision", "VERIFIED"), "/api/applications/{id}/placements/link/decision", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Креатор не выбирал эту надбавку"));
        patchAs(customer.token(), Map.of("decision", "VERIFIED"), "/api/applications/{id}/placements/gift/decision", id)
                .andExpect(status().isNotFound());

        // Креатор продолжает без промокода — бюджет пересчитывается по базе
        deleteAs(creator.token(), "/api/applications/{id}/placements/link", id).andExpect(status().isConflict());
        deleteAs(newCreator().token(), "/api/applications/{id}/placements/promo", id).andExpect(status().isForbidden());
        deleteAs(creator.token(), "/api/applications/{id}/placements/promo", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.promo.state").value("NOT_SELECTED"));
        assertThat(accrued(id)).isEqualTo(50_000L);

        // Ролик отклонён — по надбавкам больше ничего не решают
        decide(customer, id, "REJECTED", "Ролик удалён").andExpect(status().isOk());
        assertThat(accrued(id)).isZero();
        patchAs(customer.token(), Map.of("decision", "VERIFIED"), "/api/applications/{id}/placements/promo/decision", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Ролик отклонён — надбавки к нему не начисляются"));
    }

    @Test
    void submissionRulesProtectTheQuote() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchSnapshotCampaign(customer, Map.of("contentRates", List.of(
                Map.of("name", "Обзор", "ratePerThousandKopecks", 20_000L),
                Map.of("name", "Нарезка", "ratePerThousandKopecks", 8_000L))));
        Actor creator = newCreator();
        connectAccount(creator, "YOUTUBE_SHORTS", null);
        UUID id = takeOffer(creator, campaignId);

        // Без выбранной тематики ставку не посчитать
        postAs(creator.token(), Map.of("videoUrl", shortsUrl()), "/api/applications/{id}/quote", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(startsWith("Выберите тематику ролика")));
        postAs(creator.token(), Map.of("videoUrl", shortsUrl(), "contentTopic", "Танцы"), "/api/applications/{id}/quote", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(startsWith("Такой тематики нет в объявлении")));

        postAs(creator.token(), submitBody(1L, false, false), "/api/applications/{id}/submit", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Сначала рассчитайте работу по ссылке на ролик"));
        putVideo(id, "IN_PROGRESS");
        postViews(id, 3_000L, null).andExpect(status().isOk());
        postAs(creator.token(), submitBody(latestSnapshotId(id), false, false), "/api/applications/{id}/submit", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Выберите тематику ролика и рассчитайте работу ещё раз"));

        quote(creator, id, 3_000L, "Обзор");
        // Расчёт живёт 15 минут
        ageSnapshots(id, Duration.ofMinutes(20));
        postAs(creator.token(), submitBody(latestSnapshotId(id), false, false), "/api/applications/{id}/submit", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(startsWith("Расчёт старше 15 минут")));
        quote(creator, id, 3_000L, "Обзор");
        // Ролик старше недели не принимается
        jdbc.update("update application set video_published_at = ? where id = ?", ago(Duration.ofDays(8)), id);
        postAs(creator.token(), submitBody(latestSnapshotId(id), false, false), "/api/applications/{id}/submit", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(startsWith("Ролик опубликован больше 7 дней назад")));
        jdbc.update("update application set video_published_at = ? where id = ?", ago(Duration.ofDays(1)), id);
        postAs(newCreator().token(), submitBody(latestSnapshotId(id), false, false), "/api/applications/{id}/submit", id)
                .andExpect(status().isForbidden());
        postAs(creator.token(), submitBody(latestSnapshotId(id), false, false), "/api/applications/{id}/submit", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contentTopic").value("Обзор"));
        postAs(creator.token(), submitBody(latestSnapshotId(id), false, false), "/api/applications/{id}/submit", id)
                .andExpect(status().isConflict());
        decide(customer, id, "APPROVED", null).andExpect(status().isOk());
        // 3 000 просмотров по ставке тематики 200 $
        assertThat(accrued(id)).isEqualTo(60_000L);

        // Обычному объявлению надбавки и расчёты не нужны
        UUID plain = takeOffer(creator, launchCampaign(customer));
        putAs(creator.token(), Map.of("withLink", true, "withPromo", false), "/api/applications/{id}/placements", plain)
                .andExpect(status().isBadRequest());
        // Взять надбавку, которую объявление не предлагает, нельзя
        UUID baseOnly = launchSnapshotCampaign(customer, Map.of("linkBonusPerThousandKopecks", 0L));
        postAs(creator.token(), Map.of("campaignId", baseOnly, "withLink", true), "/api/applications")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Объявление не платит надбавку за ссылку в профиле"));
        // Объявление на паузе работы не принимает
        UUID paused = takeOffer(creator, baseOnly);
        patchAs(customer.token(), Map.of("status", "PAUSED"), "/api/campaigns/{id}/status", baseOnly)
                .andExpect(status().isOk());
        postAs(creator.token(), Map.of("videoUrl", shortsUrl()), "/api/applications/{id}/quote", paused)
                .andExpect(status().isBadRequest());
    }

    @Test
    void superAdminHandsOwnCampaignToCustomerWithoutChangingSnapshotOrBonus() {
        String boss = superAdmin();
        Actor owner = new Actor(boss, idOf(boss), SUPER_ADMIN_EMAIL);
        Actor recipient = newCustomer();
        postAs(boss, Map.of("amountKopecks", 100_000L, "txId", "it-handoff-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", owner.id()).andExpect(status().isCreated());
        UUID campaign = launchSnapshotCampaign(owner, Map.of("budgetKopecks", 100_000L));
        Actor author = newCreator();
        connectAccount(author, "YOUTUBE_SHORTS", null);
        UUID id = UUID.fromString(postAs(author.token(), Map.of("campaignId", campaign, "withPromo", true),
                "/api/applications").andExpect(status().isCreated()).json().required("id").asText());
        long snapshot = quote(author, id, 3_050L, null);
        postAs(author.token(), submitBody(snapshot, false, true), "/api/applications/{id}/submit", id)
                .andExpect(status().isOk());
        decide(owner, id, "APPROVED", null).andExpect(status().isOk());
        var originalWork = jdbc.queryForMap("select * from application where id=?", id);
        long ownerBalance = longColumn("select balance_kopecks from wallet where user_id=?", owner.id());
        JsonNode card = getAs(boss, "/api/campaigns/{id}", campaign).andExpect(status().isOk()).json();
        assertThat(card.required("spentKopecks").asLong()).isEqualTo(39_000L);
        postAs(boss, Map.of("userId", recipient.id(), "expectedOwnerId", owner.id(),
                        "expectedVersion", card.required("version").asLong(), "expectedApplicationsCount", 1,
                        "expectedBudgetKopecks", 100_000L, "expectedSpentKopecks", 39_000L),
                "/api/superadmin/campaigns/{id}/transfer-with-history", campaign)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.remainingKopecks").value(61_000));
        assertThat(jdbc.queryForMap("select * from application where id=?", id)).isEqualTo(originalWork);
        assertThat(longColumn("select balance_kopecks from wallet where user_id=?", owner.id())).isEqualTo(ownerBalance);
        assertThat(longColumn("select balance_kopecks from wallet where user_id=?", recipient.id())).isZero();
        patchAs(recipient.token(), Map.of("decision", "VERIFIED"),
                "/api/applications/{id}/placements/promo/decision", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.placement.promo.state").value("VERIFIED"));
        assertThat(accrued(id)).isEqualTo(39_000);
    }

    // Подменяем только внешнюю площадку. Условия и идентификатор снимка формирует настоящий расчёт.
    private long quote(Actor creator, UUID id, long views, String topic) {
        when(quotedShortsProvider.platform()).thenReturn(Platform.YOUTUBE_SHORTS);
        when(quotedShortsProvider.source()).thenReturn(ViewSource.YOUTUBE_API);
        when(quotedShortsProvider.isConfigured()).thenReturn(true);
        when(quotedShortsProvider.fetchViews(eq(creator.id()), anyCollection())).thenAnswer(invocation -> {
            Collection<String> urls = invocation.getArgument(1);
            return Map.of(urls.iterator().next(), ViewCount.total(views));
        });
        Map<String, Object> body = new HashMap<>();
        body.put("videoUrl", shortsUrl());
        if (topic != null) {
            body.put("contentTopic", topic);
        }
        return postAs(creator.token(), body, "/api/applications/{id}/quote", id)
                .andExpect(status().isOk()).json().get("snapshotId").asLong();
    }

    private Map<String, Object> submitBody(long snapshotId, boolean withLink, boolean withPromo) {
        Map<String, Object> body = new HashMap<>();
        body.put("snapshotId", snapshotId);
        body.put("withLink", withLink);
        body.put("withPromo", withPromo);
        body.put("linkProofKey", LINK_PROOF);
        body.put("promoProofKey", PROMO_PROOF);
        body.put("statsRecordingKey", "stats-recordings/stats.mp4");
        body.put("promoCommentUrl", "https://www.youtube.com/shorts/comment");
        body.put("comment", "Ролик вышел");
        return body;
    }

    private long latestSnapshotId(UUID applicationId) {
        return longColumn("select id from application_view_snapshot where application_id = ? "
                + "order by captured_at desc limit 1", applicationId);
    }

    private long accrued(UUID applicationId) {
        return longColumn("select accrued_kopecks from application where id = ?", applicationId);
    }

    private long credited(UUID applicationId) {
        return longColumn("select credited_kopecks from application where id = ?", applicationId);
    }

    private List<String> queueIds(Actor admin) {
        return getAs(admin.token(), "/api/admin/moderation/applications").andExpect(status().isOk()).json()
                .findValuesAsText("id");
    }
}
