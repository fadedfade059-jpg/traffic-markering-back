package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Модерация роликов админом на сайте: очередь, одобрение и отказ вместо заказчика */
class AdminModerationBusinessTest extends CreatorFlowSupport {

    private static final String MEMO = "/api/admin/moderation/campaigns/{id}/memo";

    @Test
    void memoIsPrivatePerCampaignAndCanBeCleared() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        UUID other = launchCampaign(customer);
        String admin = staff(Role.ADMIN);
        String rules = "Первые 15 секунд\nПроверить звук и ссылку";

        putAs(admin, Map.of("memo", "  " + rules + "  "), MEMO, campaignId)
                .andExpect(status().isOk(), jsonPath("$.memo").value(rules));
        getAs(superAdmin(), MEMO, campaignId).andExpect(status().isOk(), jsonPath("$.memo").value(rules));
        getAs(admin, MEMO, other).andExpect(status().isOk(), jsonPath("$.memo").isEmpty());

        JsonNode campaign = getAs(customer.token(), "/api/campaigns/{id}", campaignId)
                .andExpect(status().isOk(), jsonPath("$.description").value("Снять обзор приложения")).json();
        assertThat(campaign.toString()).doesNotContain("moderationMemo", "Первые 15 секунд");
        String publicId = campaign.get("publicId").asText();
        assertThat(getAs(null, "/api/public/campaigns/{id}", publicId).andExpect(status().isOk()).body())
                .doesNotContain("moderationMemo", "Первые 15 секунд");

        putAs(superAdmin(), Map.of("memo", ""), MEMO, campaignId).andExpect(status().isOk());
        getAs(admin, MEMO, campaignId).andExpect(status().isOk(), jsonPath("$.memo").isEmpty());
    }

    @Test
    void memoRequiresAdminAndAnExplicitValueOfAtMost500Characters() {
        Actor customer = fundedCustomer(FUNDS);
        UUID id = launchCampaign(customer);
        String admin = staff(Role.ADMIN);
        for (String token : List.of(customer.token(), creator(), staff(Role.FINANCE_MANAGER))) {
            getAs(token, MEMO, id).andExpect(status().isForbidden());
            putAs(token, Map.of("memo", "Нельзя"), MEMO, id).andExpect(status().isForbidden());
        }
        getAs(null, MEMO, id).andExpect(status().is4xxClientError());
        getAs(admin, MEMO, UUID.randomUUID()).andExpect(status().isNotFound());
        putAs(admin, Map.of("memo", "x".repeat(500)), MEMO, id).andExpect(status().isOk());
        putAs(admin, Map.of("memo", "x".repeat(501)), MEMO, id).andExpect(status().isBadRequest());
        putAs(admin, Map.of(), MEMO, id).andExpect(status().isBadRequest());
        getAs(admin, MEMO, id).andExpect(status().isOk(), jsonPath("$.memo").value("x".repeat(500)));
    }

    @Test
    void adminModeratesQueueOnceAndCustomerDoesNotSeeWho() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID approved = submittedApplication(creator, campaignId);
        UUID rejected = submittedApplication(creator, campaignId);
        UUID inProgress = takeOffer(creator, campaignId);
        postViews(approved, 4_000L, null).andExpect(status().isOk());
        Actor admin = newStaff(Role.ADMIN);

        List<String> queue = queueIds(admin);
        assertThat(queue).contains(approved.toString(), rejected.toString()).doesNotContain(inProgress.toString());

        moderate(admin, approved, "APPROVED", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.moderatedByName").value("Сотрудник"))
                .andExpect(jsonPath("$.moderatedAt").isNotEmpty())
                .andExpect(jsonPath("$.accruedKopecks").value(40_000));
        moderate(admin, approved, "REJECTED", "Поздно").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(startsWith("Отклик уже не ждёт модерации")));

        moderate(admin, rejected, "COMPLETED", null).andExpect(status().isBadRequest());
        moderate(admin, rejected, "REJECTED", null).andExpect(status().isBadRequest());
        moderate(admin, rejected, "REJECTED", "Ролик не по теме").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("Ролик не по теме"));
        moderate(admin, inProgress, "APPROVED", null).andExpect(status().isConflict());
        moderate(admin, UUID.randomUUID(), "APPROVED", null).andExpect(status().isNotFound());
        patchAs(admin.token(), Map.of(), "/api/admin/moderation/applications/{id}", approved)
                .andExpect(status().isBadRequest());

        assertThat(queueIds(admin)).doesNotContain(approved.toString(), rejected.toString());

        // Админ видит, кто решал; заказчику это не показываем
        JsonNode adminView = getAs(admin.token(), "/api/campaigns/{id}/applications", campaignId)
                .andExpect(status().isOk()).json();
        assertThat(adminView.findValuesAsText("moderatedByName")).contains("Сотрудник");
        JsonNode customerView = getAs(customer.token(), "/api/campaigns/{id}/applications", campaignId)
                .andExpect(status().isOk()).json();
        assertThat(customerView).hasSize(2);
        for (JsonNode row : customerView) {
            assertThat(row.get("moderatedByName").isNull()).isTrue();
        }
        JsonNode mine = myApplication(creator, rejected);
        assertThat(mine.get("status").asText()).isEqualTo("REJECTED");
        assertThat(mine.get("rejectionReason").asText()).isEqualTo("Ролик не по теме");
    }

    @Test
    void adminCanAlsoDecideAsCustomerOnForeignCampaign() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        Actor admin = newStaff(Role.ADMIN);

        decide(admin, applicationId, "APPROVED", null).andExpect(status().isOk());
        decide(admin, applicationId, "COMPLETED", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void moderationIsForAdminsOnly() {
        Actor customer = fundedCustomer(1L);
        getAs(customer.token(), "/api/admin/moderation/applications").andExpect(status().isForbidden());
        Actor creator = newCreator();
        moderate(creator, UUID.randomUUID(), "APPROVED", null).andExpect(status().isForbidden());
        getAs(null, "/api/admin/moderation/applications").andExpect(status().is4xxClientError());
    }

    private List<String> queueIds(Actor admin) {
        return getAs(admin.token(), "/api/admin/moderation/applications").andExpect(status().isOk()).json()
                .findValuesAsText("id");
    }
}
