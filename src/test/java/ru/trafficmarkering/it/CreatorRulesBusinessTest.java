package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CreatorRulesBusinessTest extends CreatorFlowSupport {
    private static final String ONE = "/api/campaigns/{id}";
    private static final String BOARD = "/api/public/campaigns/{id}";

    @Test
    void publicRulesKeepOrderAndNeverExposeTheModerationMemo() {
        Actor owner = fundedCustomer(FUNDS);
        var body = campaignFields();
        body.put("creatorRules", List.of("  В первой половине  ", "Без обрезки", "С озвучкой"));
        JsonNode created = postAs(owner.token(), body, "/api/campaigns").andExpect(status().isCreated()).json();
        String id = created.get("id").asText();
        String code = created.get("publicId").asText();
        putAs(staff(Role.ADMIN), Map.of("memo", "Только модератору"),
                "/api/admin/moderation/campaigns/{id}/memo", id).andExpect(status().isOk());
        String token = newCreator().token();
        assertThat(getAs(token, BOARD, code).andExpect(status().isOk(),
                jsonPath("$.creatorRules[0]").value("В первой половине"),
                jsonPath("$.creatorRules[2]").value("С озвучкой")).body())
                .doesNotContain("Только модератору", "moderationMemo");
        body.put("creatorRules", List.of("С озвучкой", "В первой половине"));
        putAs(owner.token(), body, ONE, id).andExpect(status().isOk());
        assertThat(getAs(null, BOARD, code).andExpect(status().isOk(),
                jsonPath("$.creatorRules[0]").value("С озвучкой"),
                jsonPath("$.creatorRules[1]").value("В первой половине"),
                jsonPath("$.creatorRules.length()").value(2)).body()).doesNotContain("Только модератору");
    }

    @Test
    void oldClientsPreserveRulesAndOnlyExplicitEmptyListRemovesThem() {
        Actor customer = fundedCustomer(FUNDS);
        var id = launchCampaign(customer);
        getAs(customer.token(), ONE, id).andExpect(status().isOk(),
                jsonPath("$.creatorRules").isArray(), jsonPath("$.creatorRules").isEmpty());
        var body = campaignFields();
        body.put("creatorRules", List.of("С озвучкой"));
        putAs(customer.token(), body, ONE, id).andExpect(status().isOk());
        body.remove("creatorRules");
        body.put("description", "Старый клиент");
        putAs(customer.token(), body, ONE, id).andExpect(status().isOk(),
                jsonPath("$.creatorRules[0]").value("С озвучкой"));
        body.put("creatorRules", List.of());
        putAs(customer.token(), body, ONE, id).andExpect(status().isOk());
        getAs(customer.token(), ONE, id).andExpect(status().isOk(),
                jsonPath("$.description").value("Старый клиент"), jsonPath("$.creatorRules").isEmpty());
    }

    @Test
    void draftValidatesEachRuleAndRejectsOversizeListsWithoutPartialWrites() {
        Actor owner = newCustomer();
        var body = Map.of("creatorRules", Collections.nCopies(20, "я".repeat(300)));
        String id = postAs(owner.token(), body, "/api/campaigns").andExpect(status().isCreated())
                .json().get("id").asText();
        for (var bad : List.of(List.of("  "), Collections.singletonList(null),
                List.of("я".repeat(301)), Collections.nCopies(21, "правило"))) {
            putAs(owner.token(), Map.of("creatorRules", bad), ONE, id).andExpect(status().isBadRequest());
        }
        getAs(owner.token(), ONE, id).andExpect(status().isOk(), jsonPath("$.creatorRules.length()").value(20));
    }
}
