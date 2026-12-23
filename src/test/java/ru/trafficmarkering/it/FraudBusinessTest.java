package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Антифрод по замерам анализатора: списанные площадкой просмотры и ролик старше объявления дают баллы,
 * подозрительный ролик ждёт решения админа, подтверждённые накрутки ограничивают и блокируют креатора.
 */
class FraudBusinessTest extends CreatorFlowSupport {

    @Test
    void droppedViewsFreezeMoneyUntilAdminClearsVideo() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        connectAccount(creator, "YOUTUBE_SHORTS", 3_000L);
        UUID applicationId = submittedApplication(creator, campaignId);
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());
        postViews(applicationId, 10_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.fraudStatus").value("CLEAN"));
        ageApprovedWork(applicationId, Duration.ofDays(8));

        // Площадка списала половину просмотров: она признала накрутку раньше нас
        postViews(applicationId, 5_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.fraudStatus").value("SUSPICIOUS"))
                .andExpect(jsonPath("$.fraudScore").value(40))
                .andExpect(jsonPath("$.fraudFlags[0].code").value("VIEWS_DROPPED"));
        // Подозрение начисление не гасит, но в кошелёк деньги не идут
        assertThat(myApplication(creator, applicationId).get("accruedKopecks").asLong()).isEqualTo(50_000L);
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(getAs(creator.token(), "/api/earnings").json().get("balanceKopecks").asLong()).isZero();
        // Креатор видит только вердикт — правила антифрода ему не раскрываем
        JsonNode mine = myApplication(creator, applicationId);
        assertThat(mine.get("fraudStatus").asText()).isEqualTo("SUSPICIOUS");
        assertThat(mine.get("fraudScore").isNull()).isTrue();
        assertThat(mine.get("fraudFlags")).isEmpty();

        Actor admin = newStaff(Role.ADMIN);
        assertThat(queue(admin, null)).contains(applicationId.toString());
        assertThat(queue(admin, "suspicious")).contains(applicationId.toString());
        assertThat(queue(admin, "all")).contains(applicationId.toString());
        assertThat(queue(admin, "fraud")).doesNotContain(applicationId.toString());
        getAs(admin.token(), "/api/admin/fraud/applications?filter=bots").andExpect(status().isBadRequest());

        getAs(admin.token(), "/api/admin/fraud/applications/{id}", applicationId).andExpect(status().isOk())
                .andExpect(jsonPath("$.creatorEmail").value(creator.email()))
                .andExpect(jsonPath("$.creatorFollowers").value(3_000))
                .andExpect(jsonPath("$.latestSnapshot.views").value(5_000))
                .andExpect(jsonPath("$.uncreditedKopecks").value(50_000));
        getAs(admin.token(), "/api/admin/fraud/applications/{id}", UUID.randomUUID()).andExpect(status().isNotFound());

        patchAs(admin.token(), Map.of("decision", "VERIFIED", "comment", "  "),
                "/api/admin/fraud/applications/{id}/review", applicationId).andExpect(status().isOk())
                .andExpect(jsonPath("$.application.fraudStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.fraudReviewComment").doesNotExist())
                .andExpect(jsonPath("$.fraudReviewedAt").isNotEmpty());
        // Ручное решение перепроверка не перебивает
        postAs(admin.token(), null, "/api/admin/fraud/applications/{id}/recheck", applicationId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.application.fraudStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.application.fraudScore").value(40));
        assertThat(queue(admin, null)).doesNotContain(applicationId.toString());

        // Начисляем по меньшему из созревшего и текущего замера: 5 000 просмотров = 500 $
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(getAs(creator.token(), "/api/earnings").json().get("balanceKopecks").asLong()).isEqualTo(50_000L);
    }

    @Test
    void confirmedFraudStopsAccrualAndTwoStrikesBlockCreator() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        Actor admin = newStaff(Role.ADMIN);

        UUID first = approvedWithViews(customer, creator, campaignId, 20_000L);
        // Ролик выложен за месяц до объявления и площадка списала просмотры: 50 + 40 баллов — накрутка
        jdbc.update("update application set video_published_at = ? where id = ?", ago(Duration.ofDays(30)), first);
        postViews(first, 10_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.fraudStatus").value("FRAUD"))
                .andExpect(jsonPath("$.fraudScore").value(90))
                .andExpect(jsonPath("$.accruedKopecks").value(200_000));
        assertThat(queue(admin, "fraud")).contains(first.toString());
        assertThat(longColumn("select spent_kopecks from campaign where id = ?", campaignId)).isEqualTo(200_000L);
        ageApprovedWork(first, Duration.ofDays(8));
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(myApplication(creator, first).path("creditedKopecks").asLong()).isZero();

        patchAs(admin.token(), Map.of("decision", "FRAUD", "comment", "Боты"),
                "/api/admin/fraud/applications/{id}/review", first).andExpect(status().isOk())
                .andExpect(jsonPath("$.application.fraudStatus").value("FRAUD"));
        assertThat(myApplication(creator, first).path("accruedKopecks").asLong()).isZero();
        assertThat(longColumn("select spent_kopecks from campaign where id = ?", campaignId)).isZero();
        JsonNode trust = creatorTrust(admin, creator);
        assertThat(trust.get("trustLevel").asText()).isEqualTo("RESTRICTED");
        assertThat(trust.get("strikes").asInt()).isEqualTo(1);
        assertThat(trust.get("manual").asBoolean()).isFalse();

        // Вторая подтверждённая накрутка — блокировка
        UUID second = approvedWithViews(customer, creator, campaignId, 8_000L);
        patchAs(admin.token(), Map.of("decision", "FRAUD"), "/api/admin/fraud/applications/{id}/review", second)
                .andExpect(status().isOk());
        assertThat(myApplication(creator, second).get("accruedKopecks").asLong()).isZero();
        trust = creatorTrust(admin, creator);
        assertThat(trust.get("trustLevel").asText()).isEqualTo("BLOCKED");
        assertThat(trust.get("strikes").asInt()).isEqualTo(2);
        assertThat(trust.get("totalApplications").asInt()).isEqualTo(2);
        postAs(creator.token(), Map.of("campaignId", campaignId), "/api/applications").andExpect(status().isForbidden());

        // Ошиблись — вернули на автоматику: вердикт пересчитан по правилам, деньги снова идут
        patchAs(admin.token(), Map.of("decision", "AUTO", "comment", "Пересмотр"),
                "/api/admin/fraud/applications/{id}/review", second).andExpect(status().isOk())
                .andExpect(jsonPath("$.application.fraudStatus").value("CLEAN"))
                .andExpect(jsonPath("$.fraudReviewedAt").doesNotExist());
        assertThat(myApplication(creator, second).get("accruedKopecks").asLong()).isEqualTo(80_000L);
        assertThat(creatorTrust(admin, creator).get("trustLevel").asText()).isEqualTo("RESTRICTED");
    }

    @Test
    void recheckPicksUpNewFactsAndManualTrustOverridesRules() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        Actor admin = newStaff(Role.ADMIN);
        UUID applicationId = approvedWithViews(customer, creator, campaignId, 60_000L);
        // Для новичка применяются только условия кампании.
        assertThat(myApplication(creator, applicationId).get("accruedKopecks").asLong()).isEqualTo(600_000L);

        // Анализатор узнал дату публикации — ролик старше объявления
        jdbc.update("update application set video_published_at = ? where id = ?", ago(Duration.ofDays(3)), applicationId);
        postAs(admin.token(), null, "/api/admin/fraud/applications/{id}/recheck", applicationId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.application.fraudStatus").value("SUSPICIOUS"))
                .andExpect(jsonPath("$.application.fraudFlags[0].code").value("OLD_VIDEO"));
        jdbc.update("update application set video_published_at = null where id = ?", applicationId);
        JsonNode recheckAll = postAs(admin.token(), null, "/api/admin/fraud/recheck").andExpect(status().isOk()).json();
        assertThat(recheckAll.get("checked").asInt()).isPositive();
        assertThat(myApplication(creator, applicationId).get("fraudStatus").asText()).isEqualTo("CLEAN");

        // Проверенному креатору потолок просмотров не нужен
        patchAs(admin.token(), Map.of("trustLevel", "TRUSTED", "note", "Известный блогер"),
                "/api/admin/fraud/creators/{id}/trust", creator.id()).andExpect(status().isOk())
                .andExpect(jsonPath("$.trustLevel").value("TRUSTED"))
                .andExpect(jsonPath("$.manual").value(true));
        postViews(applicationId, 60_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.accruedKopecks").value(600_000))
                .andExpect(jsonPath("$.creatorTrustLevel").value("TRUSTED"));

        // Снять ручную отметку — уровень снова считается по истории: чистых оплаченных роликов нет
        Map<String, Object> auto = new java.util.HashMap<>();
        auto.put("trustLevel", null);
        patchAs(admin.token(), auto, "/api/admin/fraud/creators/{id}/trust", creator.id()).andExpect(status().isOk())
                .andExpect(jsonPath("$.trustLevel").value("NEW"))
                .andExpect(jsonPath("$.manual").value(false));

        patchAs(admin.token(), Map.of("trustLevel", "TRUSTED"), "/api/admin/fraud/creators/{id}/trust", customer.id())
                .andExpect(status().isNotFound());
        assertThat(getAs(admin.token(), "/api/admin/fraud/creators").andExpect(status().isOk()).json()
                .findValuesAsText("email")).contains(creator.email());
    }

    @Test
    void fraudDeskIsForAdminsOnly() {
        Actor customer = fundedCustomer(1L);
        getAs(customer.token(), "/api/admin/fraud/applications").andExpect(status().isForbidden());
        getAs(newCreator().token(), "/api/admin/fraud/creators").andExpect(status().isForbidden());
        Actor admin = newStaff(Role.ADMIN);
        patchAs(admin.token(), Map.of("comment", "без решения"),
                "/api/admin/fraud/applications/{id}/review", UUID.randomUUID()).andExpect(status().isBadRequest());
        patchAs(admin.token(), Map.of("decision", "VERIFIED"),
                "/api/admin/fraud/applications/{id}/review", UUID.randomUUID()).andExpect(status().isNotFound());
    }

    private UUID approvedWithViews(Actor customer, Actor creator, UUID campaignId, long views) {
        UUID applicationId = submittedApplication(creator, campaignId);
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());
        postViews(applicationId, views, null).andExpect(status().isOk());
        return applicationId;
    }

    private List<String> queue(Actor admin, String filter) {
        String url = filter == null ? "/api/admin/fraud/applications" : "/api/admin/fraud/applications?filter=" + filter;
        return getAs(admin.token(), url).andExpect(status().isOk()).json().findValuesAsText("id");
    }

    private JsonNode creatorTrust(Actor admin, Actor creator) {
        for (JsonNode row : getAs(admin.token(), "/api/admin/fraud/creators").andExpect(status().isOk()).json()) {
            if (row.get("userId").asLong() == creator.id()) {
                return row;
            }
        }
        throw new AssertionError("Креатора " + creator.id() + " нет в списке антифрода");
    }
}
