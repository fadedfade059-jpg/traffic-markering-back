package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Отклик креатора на объявление «оплата за просмотры»: от взятия оффера до решения заказчика */
class ApplicationFlowBusinessTest extends CreatorFlowSupport {

    private static final String STATS_RECORDING = "stats-recordings/stats.mp4";

    @Test
    void approvedVideoAccruesByViewsAndCompletionKeepsMoney() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();

        UUID applicationId = takeOffer(creator, campaignId);
        // Повторное «взять в работу» без ролика возвращает тот же отклик
        UUID again = takeOffer(creator, campaignId);
        assertThat(again).isEqualTo(applicationId);
        assertThat(myApplication(creator, applicationId).get("status").asText()).isEqualTo("IN_PROGRESS");
        // Пока ролика нет, заказчику решать не о чем
        assertThat(getAs(customer.token(), "/api/campaigns/{id}/applications", campaignId)
                .andExpect(status().isOk()).json()).isEmpty();

        putVideo(applicationId, "PENDING");
        JsonNode forCustomer = getAs(customer.token(), "/api/campaigns/{id}/applications", campaignId)
                .andExpect(status().isOk()).json();
        assertThat(forCustomer).hasSize(1);
        assertThat(forCustomer.get(0).get("status").asText()).isEqualTo("PENDING");

        postViews(applicationId, 12_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.views").value(12_000))
                .andExpect(jsonPath("$.fraudStatus").value("CLEAN"));
        // До одобрения просмотры не стоят денег
        assertThat(myApplication(creator, applicationId).get("accruedKopecks").asLong()).isZero();

        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.moderatedByName").value("Заказчик Тестов"));
        // В списке откликов заказчику не показываем, кто из менеджеров решал
        assertThat(getAs(customer.token(), "/api/campaigns/{id}/applications", campaignId)
                .andExpect(status().isOk()).json().get(0).get("moderatedByName").isNull()).isTrue();

        // 12 000 просмотров × 100 $ за тысячу = 1 200 $
        JsonNode approved = myApplication(creator, applicationId);
        assertThat(approved.get("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.get("accruedKopecks").asLong()).isEqualTo(120_000L);
        assertThat(approved.get("creditedKopecks").asLong()).isZero();
        JsonNode campaign = getAs(customer.token(), "/api/campaigns/{id}", campaignId).andExpect(status().isOk()).json();
        assertThat(campaign.get("spentKopecks").asLong()).isEqualTo(120_000L);
        assertThat(campaign.get("remainingKopecks").asLong()).isEqualTo(BUDGET - 120_000L);
        assertThat(campaign.get("totalViews").asLong()).isEqualTo(12_000L);
        // Креатору ушло уведомление об одобрении
        assertThat(longColumn("select count(*) from task where type = 'NOTIFICATION' and payload like ? "
                + "and payload like ?", "%" + creator.email() + "%", "%одобрен%")).isEqualTo(1L);

        // Отозвать одобренный отклик креатор уже не может
        deleteAs(creator.token(), "/api/applications/{id}", applicationId).andExpect(status().isConflict());

        decide(customer, applicationId, "COMPLETED", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));
        assertThat(myApplication(creator, applicationId).get("accruedKopecks").asLong()).isEqualTo(120_000L);
    }

    @Test
    void viewsGrowAccrualUntilBudgetRunsOut() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer, Map.of("budgetKopecks", 1_000_000L,
                "ratePerThousandKopecks", 30_000L));
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());

        // 5 000 × 300 $ за тысячу = 1 500 $
        postViews(applicationId, 5_000L, Map.of("RU", 3_000L, "us", 1_000L)).andExpect(status().isOk())
                .andExpect(jsonPath("$.accruedKopecks").value(150_000));
        // Новичку оплачивается не больше 50 000 просмотров (15 000 $), а бюджет всего 10 000 $ — упираемся в бюджет
        postViews(applicationId, 1_000_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.accruedKopecks").value(1_000_000));
        assertThat(longColumn("select spent_kopecks from campaign where id = ?", campaignId)).isEqualTo(1_000_000L);

        JsonNode history = getAs(creator.token(), "/api/applications/{id}/views/history", applicationId)
                .andExpect(status().isOk()).json();
        assertThat(history).hasSize(2);
        assertThat(history.get(0).get("views").asLong()).isEqualTo(1_000_000L);
        assertThat(history.get(1).get("countryViews").get("US").asLong()).isEqualTo(1_000L);
        assertThat(history.get(1).get("source").asText()).isEqualTo("MANUAL");
    }

    @Test
    void rejectionNeedsReasonAndTakesMoneyBack() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        postViews(applicationId, 8_000L, null).andExpect(status().isOk());
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());
        assertThat(myApplication(creator, applicationId).get("accruedKopecks").asLong()).isEqualTo(80_000L);

        decide(customer, applicationId, "REJECTED", "  ").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Укажите причину отказа: её увидит креатор"));
        decide(customer, applicationId, "REJECTED", "Нет упоминания бренда").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        JsonNode rejected = myApplication(creator, applicationId);
        assertThat(rejected.get("rejectionReason").asText()).isEqualTo("Нет упоминания бренда");
        assertThat(rejected.get("accruedKopecks").asLong()).isZero();
        assertThat(longColumn("select spent_kopecks from campaign where id = ?", campaignId)).isZero();
        // Отклонённый тоже не отозвать
        deleteAs(creator.token(), "/api/applications/{id}", applicationId).andExpect(status().isConflict());
    }

    @Test
    void customerDecisionRules() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID inProgress = takeOffer(creator, campaignId);

        decide(customer, inProgress, "APPROVED", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Креатор ещё не приложил ролик"));
        putVideo(inProgress, "PENDING");
        decide(customer, inProgress, "PENDING", null).andExpect(status().isBadRequest());
        decide(customer, inProgress, "IN_PROGRESS", null).andExpect(status().isBadRequest());

        Actor stranger = fundedCustomer(1L);
        decide(stranger, inProgress, "APPROVED", null).andExpect(status().isForbidden());
        getAs(stranger.token(), "/api/campaigns/{id}/applications", campaignId).andExpect(status().isForbidden());
        // Креатор не решает за заказчика
        decide(creator, inProgress, "APPROVED", null).andExpect(status().isForbidden());
        decide(customer, UUID.randomUUID(), "APPROVED", null).andExpect(status().isNotFound());
        patchAs(customer.token(), Map.of(), "/api/applications/{id}/status", inProgress)
                .andExpect(status().isBadRequest());

        assertThat(myApplication(creator, inProgress).get("status").asText()).isEqualTo("PENDING");
    }

    @Test
    void creatorWithdrawsOwnPendingApplicationOnly() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        Actor other = newCreator();
        UUID inProgress = takeOffer(creator, campaignId);

        deleteAs(other.token(), "/api/applications/{id}", inProgress).andExpect(status().isForbidden());
        deleteAs(creator.token(), "/api/applications/{id}", inProgress).andExpect(status().isNoContent());
        assertThat(getAs(creator.token(), "/api/applications/my").andExpect(status().isOk()).json()).isEmpty();
        deleteAs(creator.token(), "/api/applications/{id}", inProgress).andExpect(status().isNotFound());

        UUID pending = submittedApplication(creator, campaignId);
        deleteAs(creator.token(), "/api/applications/{id}", pending).andExpect(status().isNoContent());
        assertThat(longColumn("select count(*) from application where id = ?", pending)).isZero();
    }

    @Test
    void offerMustBeActiveOpenAndNotOwn() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();

        postAs(creator.token(), Map.of("campaignId", UUID.randomUUID()), "/api/applications")
                .andExpect(status().isNotFound());
        postAs(creator.token(), Map.of(), "/api/applications").andExpect(status().isBadRequest());

        UUID paused = launchCampaign(customer);
        patchAs(customer.token(), Map.of("status", "PAUSED"), "/api/campaigns/{id}/status", paused)
                .andExpect(status().isOk());
        postAs(creator.token(), Map.of("campaignId", paused), "/api/applications")
                .andExpect(status().isBadRequest());

        UUID future = launchCampaign(customer, Map.of("startsAt", Instant.now().plus(Duration.ofDays(3)).toString()));
        postAs(creator.token(), Map.of("campaignId", future), "/api/applications")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        "Объявление начнёт принимать отклики позже — даты приёма указаны на странице объявления"));

        UUID expired = launchCampaign(customer);
        jdbc.update("update campaign set ends_at = ? where id = ?", ago(Duration.ofDays(1)), expired);
        postAs(creator.token(), Map.of("campaignId", expired), "/api/applications")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Срок действия объявления истёк"));

        // Админ проходит проверку роли креатора, но на своё объявление откликнуться не может
        Actor admin = newStaff(Role.ADMIN);
        UUID adminOwn = launchCampaign(customer);
        jdbc.update("update campaign set customer_id = ? where id = ?", admin.id(), adminOwn);
        postAs(admin.token(), Map.of("campaignId", adminOwn), "/api/applications")
                .andExpect(status().isForbidden());

        // Заказчик не откликается вовсе
        postAs(customer.token(), Map.of("campaignId", paused), "/api/applications").andExpect(status().isForbidden());
        getAs(customer.token(), "/api/applications/my").andExpect(status().isForbidden());
    }

    @Test
    void videoLimitPerCreatorCountsSubmittedVideos() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer, Map.of("maxVideosPerCreator", 1));
        Actor creator = newCreator();
        submittedApplication(creator, campaignId);

        postAs(creator.token(), Map.of("campaignId", campaignId), "/api/applications")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        "По этому объявлению от одного креатора принимается не больше 1 ролика"));

        UUID roomy = launchCampaign(customer, Map.of("maxVideosPerCreator", 2));
        submittedApplication(creator, roomy);
        submittedApplication(creator, roomy);
        postAs(creator.token(), Map.of("campaignId", roomy), "/api/applications")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        "По этому объявлению от одного креатора принимается не больше 2 роликов"));
    }

    @Test
    void attachingVideoChecksPlatformAccountAndDuplicates() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer, Map.of("platforms", List.of("YOUTUBE_SHORTS")));
        Actor creator = newCreator();
        UUID applicationId = takeOffer(creator, campaignId);

        Map<String, Object> body = new HashMap<>();
        body.put("videoUrl", shortsUrl());
        // Без записи статистики ролик не подать
        putAs(creator.token(), body, "/api/applications/{id}/video", applicationId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Приложите запись экрана со статистикой")));
        body.put("statsRecordingKey", "campaign-photos/stats.mp4");
        putAs(creator.token(), body, "/api/applications/{id}/video", applicationId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Файл не из загрузки записи статистики")));
        body.put("statsRecordingKey", STATS_RECORDING);
        body.put("videoUrl", "https://example.com/video/1");
        putAs(creator.token(), body, "/api/applications/{id}/video", applicationId)
                .andExpect(status().isBadRequest());
        body.put("videoUrl", "https://www.tiktok.com/@me/video/1234567890");
        putAs(creator.token(), body, "/api/applications/{id}/video", applicationId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Объявление не принимает ролики")));
        String url = shortsUrl();
        body.put("videoUrl", url);
        putAs(creator.token(), body, "/api/applications/{id}/video", applicationId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Привяжите аккаунт")));

        // Чужой отклик трогать нельзя
        Actor other = newCreator();
        putAs(other.token(), body, "/api/applications/{id}/video", applicationId).andExpect(status().isForbidden());
        putAs(creator.token(), Map.of(), "/api/applications/{id}/video", applicationId)
                .andExpect(status().isBadRequest());

        // Аккаунт привязан, но счётчик просмотров площадки в тестах не настроен — подача не проходит целиком
        connectAccount(creator, "YOUTUBE_SHORTS", 10_000L);
        body.put("comment", "Мой ролик");
        putAs(creator.token(), body, "/api/applications/{id}/video", applicationId)
                .andExpect(status().isServiceUnavailable());
        assertThat(myApplication(creator, applicationId).get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(myApplication(creator, applicationId).get("videoUrl").isNull()).isTrue();
        postAs(creator.token(), Map.of("campaignId", campaignId, "videoUrl", shortsUrl(),
                "statsRecordingKey", STATS_RECORDING), "/api/applications")
                .andExpect(status().isServiceUnavailable());

        // Тот же ролик уже подан: своим откликом — одно сообщение, чужим — другое
        UUID first = submittedApplication(other, campaignId);
        String taken = stringColumn("select video_url from application where id = ?", first);
        body.put("videoUrl", taken);
        connectAccount(other, "YOUTUBE_SHORTS", null);
        putAs(creator.token(), body, "/api/applications/{id}/video", applicationId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Этот ролик уже подан на площадке другим креатором"));
        UUID second = takeOffer(other, campaignId);
        putAs(other.token(), body, "/api/applications/{id}/video", second)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Этот ролик уже подан по объявлению")));

        // Ролик уже приложен — второй раз нельзя
        putAs(other.token(), body, "/api/applications/{id}/video", first).andExpect(status().isConflict());
    }

    @Test
    void blockedCreatorCannotTakeOffers() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID applicationId = takeOffer(creator, campaignId);
        Actor admin = newStaff(Role.ADMIN);

        patchAs(admin.token(), Map.of("trustLevel", "BLOCKED", "note", "Накрутка"),
                "/api/admin/fraud/creators/{id}/trust", creator.id()).andExpect(status().isOk());

        UUID another = launchCampaign(customer);
        postAs(creator.token(), Map.of("campaignId", another), "/api/applications")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(
                        "Аккаунт заблокирован за накрутку просмотров: откликаться на объявления нельзя"));
        connectAccount(creator, "YOUTUBE_SHORTS", null);
        putAs(creator.token(), Map.of("videoUrl", shortsUrl()), "/api/applications/{id}/video", applicationId)
                .andExpect(status().isForbidden());
    }

    @Test
    void viewHistoryIsOpenToItsCreatorCustomerAndAdminOnly() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        postViews(applicationId, 700L, null).andExpect(status().isOk());

        assertThat(getAs(customer.token(), "/api/applications/{id}/views/history", applicationId)
                .andExpect(status().isOk()).json()).hasSize(1);
        assertThat(getAs(newStaff(Role.ADMIN).token(), "/api/applications/{id}/views/history", applicationId)
                .andExpect(status().isOk()).json()).hasSize(1);
        getAs(newCreator().token(), "/api/applications/{id}/views/history", applicationId)
                .andExpect(status().isForbidden());
        getAs(fundedCustomer(1L).token(), "/api/applications/{id}/views/history", applicationId)
                .andExpect(status().isForbidden());
        getAs(creator.token(), "/api/applications/{id}/views/history", UUID.randomUUID())
                .andExpect(status().isNotFound());
    }
}
