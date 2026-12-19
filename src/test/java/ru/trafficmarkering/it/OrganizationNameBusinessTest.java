package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrganizationNameBusinessTest extends CreatorFlowSupport {
    private static final String ONE = "/api/campaigns/{id}";
    private static final String BOARD = "/api/public/campaigns";

    @Test
    void publicNameBelongsToOneOfferAndGuestsStillCannotSeeTheAccount() {
        Actor customer = fundedCustomer(FUNDS);
        var body = campaignFields();
        body.put("organizationName", "  Студия «Север»  ");
        JsonNode created = postAs(customer.token(), body, "/api/campaigns")
                .andExpect(status().isCreated(), jsonPath("$.organizationName").value("Студия «Север»")).json();
        String code = created.get("publicId").asText();
        String creator = newCreator().token();

        getAs(null, BOARD + "/{code}", code).andExpect(status().isOk(),
                jsonPath("$.organizationName").value("Студия «Север»"),
                jsonPath("$.customerName").doesNotExist(), jsonPath("$.customerId").doesNotExist());
        getAs(creator, BOARD + "/{code}", code).andExpect(status().isOk(),
                jsonPath("$.organizationName").value("Студия «Север»"));
        for (String token : new String[]{null, creator}) {
            JsonNode board = getAs(token, BOARD).andExpect(status().isOk()).json();
            JsonNode match = null;
            for (JsonNode row : board) {
                if (code.equals(row.path("publicId").asText())) {
                    match = row;
                    break;
                }
            }
            assertThat(match).isNotNull();
            assertThat(match.path("organizationName").asText()).isEqualTo("Студия «Север»");
            if (token == null) {
                assertThat(match.hasNonNull("customerName")).isFalse();
            }
        }

        var other = launchCampaign(customer);
        getAs(customer.token(), ONE, other).andExpect(status().isOk(),
                jsonPath("$.organizationName").doesNotExist(),
                jsonPath("$.customerName").value(created.get("customerName").asText()));
    }

    @Test
    void editsAreIndependentOfTheProfileAndOldClientsCannotResetTheName() {
        Actor owner = fundedCustomer(FUNDS);
        var id = launchCampaign(owner, Map.of("organizationName", "Первый"));
        var body = campaignFields();
        body.put("organizationName", "Второй");
        putAs(owner.token(), body, ONE, id).andExpect(status().isOk());
        body.remove("organizationName");
        putAs(owner.token(), body, ONE, id).andExpect(status().isOk(),
                jsonPath("$.organizationName").value("Второй"));
        body.put("organizationName", "  ");
        putAs(owner.token(), body, ONE, id).andExpect(status().isOk());
        getAs(owner.token(), ONE, id).andExpect(status().isOk(), jsonPath("$.organizationName").doesNotExist());
    }

    @Test
    void draftAcceptsOneHundredCharactersAndRejectsLongerNamesWithoutOverwriting() {
        Actor owner = newCustomer();
        String name = "Я".repeat(100);
        String id = postAs(owner.token(), Map.of("organizationName", name), "/api/campaigns")
                .andExpect(status().isCreated()).json().get("id").asText();
        putAs(owner.token(), Map.of("organizationName", name + "!"), ONE, id).andExpect(status().isBadRequest());
        getAs(owner.token(), ONE, id).andExpect(status().isOk(), jsonPath("$.organizationName").value(name));
        putAs(owner.token(), Map.of("organizationName", ""), ONE, id)
                .andExpect(status().isOk(), jsonPath("$.organizationName").doesNotExist());
    }
}
