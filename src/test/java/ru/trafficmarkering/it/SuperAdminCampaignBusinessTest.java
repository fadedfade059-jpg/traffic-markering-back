package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static ru.trafficmarkering.it.CustomerMoneySupport.find;

class SuperAdminCampaignBusinessTest extends CreatorFlowSupport {
    private static final String LIST = "/api/superadmin/campaigns";
    private static final String PREVIEW = LIST + "/{id}/creator-preview";

    @Test
    void compactListIncludesDifferentOwnersDraftsAndRealBudgetStates() {
        Actor first = fundedCustomer(100_000L);
        Actor second = newCustomer();
        UUID active = launchCampaign(first, Map.of("budgetKopecks", 100_000L, "organizationName", "Студия"));
        UUID paused = launchCampaign(second, Map.of("budgetKopecks", 0L));
        JsonNode draft = postAs(second.token(), null, "/api/campaigns/drafts").andExpect(status().isOk()).json();
        JsonNode rows = getAs(superAdmin(), LIST).andExpect(status().isOk()).json();
        JsonNode campaign = find(rows, "id", active.toString());
        var fields = new ArrayList<String>();
        campaign.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("id", "publicId", "title", "organizationName", "customerName",
                "status", "statusDescription", "remainingKopecks", "budgetExhausted");
        assertThat(campaign.required("customerName").asText()).isEqualTo("Заказчик Тестов");
        assertThat(campaign.required("organizationName").asText()).isEqualTo("Студия");
        assertThat(campaign.required("remainingKopecks").asLong()).isEqualTo(100_000L);
        assertThat(campaign.required("budgetExhausted").asBoolean()).isFalse();
        JsonNode waiting = find(rows, "id", paused.toString());
        assertThat(waiting.required("statusDescription").asText()).isEqualTo("На паузе — ждёт бюджета");
        assertThat(waiting.required("budgetExhausted").asBoolean()).isFalse();
        JsonNode empty = find(rows, "id", draft.required("id").asText());
        assertThat(empty.required("status").asText()).isEqualTo("DRAFT");
        assertThat(empty.required("budgetExhausted").asBoolean()).isFalse();

        UUID work = submittedApplication(newCreator(), active);
        decide(first, work, "APPROVED", null).andExpect(status().isOk());
        postViews(work, 10_000L, null).andExpect(status().isOk());
        JsonNode exhausted = find(getAs(superAdmin(), LIST).andExpect(status().isOk()).json(), "id", active.toString());
        assertThat(exhausted.required("status").asText()).isEqualTo("ACTIVE");
        assertThat(exhausted.required("remainingKopecks").asLong()).isZero();
        assertThat(exhausted.required("budgetExhausted").asBoolean()).isTrue();
        patchAs(first.token(), Map.of("status", "COMPLETED"), "/api/campaigns/{id}/status", active)
                .andExpect(status().isOk());
        JsonNode done = find(getAs(superAdmin(), LIST).andExpect(status().isOk()).json(), "id", active.toString());
        assertThat(done.required("status").asText()).isEqualTo("COMPLETED");
        assertThat(done.required("budgetExhausted").asBoolean()).isFalse();
    }

    @Test
    void previewOfAnotherCustomersDraftHidesPromoAndCannotModifyIt() {
        Actor owner = newCustomer();
        UUID id = launchSnapshotCampaign(owner, Map.of("status", "DRAFT", "budgetKopecks", 0L));
        JsonNode before = getAs(owner.token(), "/api/campaigns/{id}", id).andExpect(status().isOk()).json();
        assertThat(before.hasNonNull("promoUrl")).isTrue();
        assertThat(before.hasNonNull("promoCode")).isTrue();

        JsonNode preview = getAs(superAdmin(), PREVIEW, id).andExpect(status().isOk()).json();
        for (String field : List.of("id", "publicId", "status", "title", "remainingKopecks", "offersLink",
                "offersPromo", "promoBenefit", "applicationsCount")) {
            assertThat(preview.required(field)).as(field).isEqualTo(before.required(field));
        }
        for (String field : List.of("promoUrl", "promoCode", "version", "transferredBudgetKopecks", "handedOff")) {
            assertThat(preview.hasNonNull(field)).as(field).isFalse();
        }
        getAs(creator(), "/api/public/campaigns/{publicId}", preview.required("publicId").asText())
                .andExpect(status().isNotFound());
        getAs(superAdmin(), PREVIEW, UUID.randomUUID()).andExpect(status().isNotFound());
        postAs(superAdmin(), Map.of(), LIST).andExpect(status().isMethodNotAllowed());
        putAs(superAdmin(), Map.of("title", "Правка"), PREVIEW, id).andExpect(status().isMethodNotAllowed());
        patchAs(superAdmin(), Map.of("status", "ACTIVE"), PREVIEW, id).andExpect(status().isMethodNotAllowed());
        deleteAs(superAdmin(), PREVIEW, id).andExpect(status().isMethodNotAllowed());

        JsonNode after = getAs(owner.token(), "/api/campaigns/{id}", id).andExpect(status().isOk()).json();
        for (String field : List.of("version", "status", "title", "promoUrl", "promoCode", "applicationsCount",
                "customerId", "budgetKopecks", "spentKopecks")) {
            assertThat(after.required(field)).as(field).isEqualTo(before.required(field));
        }
    }

    @Test
    void requiresSuperAdminInTokenAndInCurrentAccountEvenForTheOwner() {
        String customer = customer();
        String draft = postAs(customer, null, "/api/campaigns/drafts").andExpect(status().isOk()).json()
                .required("id").asText();
        var tabs = getAs(superAdmin(), "/api/auth/me").andExpect(status().isOk()).json().required("tabs");
        var tab = find(tabs, "key", "ADMIN_OFFERS");
        assertThat(tab.required("label").asText()).isEqualTo("Все офферы");
        assertThat(tab.required("shortLabel").asText()).isEqualTo("Офферы");
        assertThat(tab.required("path").asText()).isEqualTo("/app/admin/offers");
        assertThat(tab.required("icon").asText()).isEqualTo("eye");
        getAs(null, LIST).andExpect(status().isUnauthorized());
        getAs(null, PREVIEW, draft).andExpect(status().isUnauthorized());

        // У отдельного тестового сотрудника сохранился прежний токен, но права в базе уже сняты.
        Actor former = newStaff(Role.SUPER_ADMIN);
        jdbc.update("update users set role = 'ADMIN' where id = ?", former.id());
        for (String token : List.of(customer, creator(), staff(Role.ADMIN), staff(Role.FINANCE_MANAGER),
                SERVICE_TOKEN, former.token())) {
            getAs(token, LIST).andExpect(status().isForbidden());
            getAs(token, PREVIEW, draft).andExpect(status().isForbidden());
        }
    }
}
