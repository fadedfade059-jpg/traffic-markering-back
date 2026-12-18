package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Внешний анализатор просмотров: доступ по сервисному секрету и проверка присланных цифр */
class TechApiBusinessTest extends CreatorFlowSupport {

    @Test
    void analyzerPostsViewsWithGeographyAndHistoryKeepsEverySnapshot() {
        Actor customer = fundedCustomer(FUNDS);
        // Регион оффера сохраняется, но на оплату не влияет: географию автоматически не проверяем
        UUID campaignId = launchCampaign(customer, Map.of("viewRegion", "CIS"));
        assertThat(stringColumn("select view_region from campaign where id = ?", campaignId)).isEqualTo("CIS");
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());

        // Без географии оплачиваются все просмотры: 3 000 × 100 $ за тысячу
        postViews(applicationId, 3_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.viewsGeographyKnown").doesNotExist())
                .andExpect(jsonPath("$.accruedKopecks").value(30_000));
        // Секрет можно передать и заголовком X-Auth-Token; коды стран приводятся к верхнему регистру
        Map<String, Object> body = Map.of("views", 5_000L, "countryViews", Map.of(" ru ", 2_000L, "KZ", 500L, "US", 2_000L));
        call(patch("/api/tech/applications/{id}/views", applicationId).header("X-Auth-Token", SERVICE_TOKEN), null, body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.views").value(5_000))
                // Страны не важны: оплачиваются все 5 000 просмотров
                .andExpect(jsonPath("$.accruedKopecks").value(50_000));

        assertThat(longColumn("select count(*) from application_view_snapshot where application_id = ?", applicationId))
                .isEqualTo(2L);
        assertThat(stringColumn("select country_views from application where id = ?", applicationId))
                .contains("RU").contains("KZ");
        // Админ тоже может прислать цифры руками
        postAsAdmin(applicationId);
    }

    @Test
    void malformedViewsAreRejected() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, launchCampaign(customer));

        postViews(applicationId, 100L, Map.of("RUS", 10L)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        "Просмотры по странам: коды стран из двух букв, значения не меньше нуля"));
        postViews(applicationId, 100L, Map.of("RU", -1L)).andExpect(status().isBadRequest());
        postViews(applicationId, 100L, Map.of("RU", 80L, "KZ", 30L)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Просмотры по странам не могут превышать общее число просмотров"));
        postViews(applicationId, -5L, null).andExpect(status().isBadRequest());
        patchAs(SERVICE_TOKEN, new HashMap<>(), "/api/tech/applications/{id}/views", applicationId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Количество просмотров обязательно"));
        postViews(UUID.randomUUID(), 100L, null).andExpect(status().isNotFound());

        assertThat(longColumn("select count(*) from application_view_snapshot where application_id = ?", applicationId))
                .isZero();
    }

    @Test
    void onlyServiceAndAdminsReachTechApi() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, launchCampaign(customer));
        Map<String, Object> body = Map.of("views", 1_000_000L);

        patchAs(creator.token(), body, "/api/tech/applications/{id}/views", applicationId).andExpect(status().isForbidden());
        patchAs(customer.token(), body, "/api/tech/applications/{id}/views", applicationId).andExpect(status().isForbidden());
        patchAs("wrong-secret", body, "/api/tech/applications/{id}/views", applicationId)
                .andExpect(status().is4xxClientError());
        patchAs(null, body, "/api/tech/applications/{id}/views", applicationId).andExpect(status().is4xxClientError());
        assertThat(longColumn("select views from application where id = ?", applicationId)).isZero();
    }

    private void postAsAdmin(UUID applicationId) {
        patchAs(newStaff(Role.ADMIN).token(), Map.of("views", 6_000L), "/api/tech/applications/{id}/views", applicationId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.views").value(6_000));
    }
}
