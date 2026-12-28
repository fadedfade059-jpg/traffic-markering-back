package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrandMaterialFoldersBusinessTest extends CustomerMoneySupport {
    private static final String CAMPAIGN = "/api/campaigns/{id}";
    private static final String PAGE = "/api/public/campaigns/{id}";
    private static final String CHARACTER = "/api/brand/{id}/character";
    private static final String URL = "https://example.test/guide";
    private static final String KEY = "campaign-materials/it/guide.pdf";

    private Map<String, Object> brand() {
        var request = campaign("Тестовая реклама · синтетические персонажи", MIN_BUDGET);
        request.put("brandAccounts", true);
        request.put("status", "ACTIVE");
        return request;
    }

    private JsonNode launch(String owner) {
        return postAs(owner, brand(), "/api/campaigns").andExpect(status().isCreated()).json();
    }

    private String folder(String owner, String id, String name) {
        var profiles = postAs(owner, Map.of("name", name), CHARACTER, id)
                .andExpect(status().isOk()).json().get("characters");
        for (var profile : profiles) {
            if (name.equals(profile.path("name").asText())) return profile.get("id").asText();
        }
        throw new AssertionError("Expected new character");
    }

    private JsonNode read(String owner, String id) {
        return getAs(owner, CAMPAIGN, id).andExpect(status().isOk()).json().get("materials");
    }

    @Test
    void fileAndLinkKeepFolderAfterReloadRenameAndOldClientReorderAndSupportExplicitMoveToShared() {
        String owner = fundedCustomer(MIN_BUDGET);
        var campaign = launch(owner);
        String id = campaign.get("id").asText();
        String publicId = campaign.get("publicId").asText();
        String a = folder(owner, id, "Мира"), b = folder(owner, id, "Кира");
        var request = brand();
        request.put("materials", List.of(
                Map.of("kind", "FILE", "fileKey", KEY, "characterId", a),
                Map.of("kind", "LINK", "url", URL, "characterId", b),
                Map.of("kind", "LINK", "url", URL + "/all")));
        putAs(owner, request, CAMPAIGN, id).andExpect(status().isOk());
        var saved = read(owner, id);
        assertThat(saved.at("/0/characterId").asText()).isEqualTo(a);
        assertThat(saved.at("/1/characterId").asText()).isEqualTo(b);
        assertThat(saved.at("/2").hasNonNull("characterId")).isFalse();
        postAs(owner, Map.of("id", a, "name", "Мира 2"), CHARACTER, id).andExpect(status().isOk());
        assertThat(read(owner, id).at("/0/characterName").asText()).isEqualTo("Мира 2");
        var client = creator();
        var board = getAs(client, PAGE, publicId).andExpect(status().isOk()).json().get("materials");
        assertThat(board.at("/0/characterName").asText()).isEqualTo("Мира 2");
        assertThat(board.at("/1/characterName").asText()).isEqualTo("Кира");
        var guest = getAs(null, PAGE, publicId).andExpect(status().isOk()).json().get("materials");
        assertThat(guest).hasSize(3);
        for (var row : guest) {
            for (String field : List.of("url", "fileKey", "characterId", "characterName"))
                assertThat(row.hasNonNull(field)).isFalse();
        }
        postAs(owner, Map.of("id", b, "enabled", false), CHARACTER, id).andExpect(status().isOk());
        var hidden = getAs(client, PAGE, publicId).andExpect(status().isOk()).json().at("/materials/1");
        assertThat(hidden.hasNonNull("characterName") || hidden.hasNonNull("characterId")).isFalse();

        request.put("materials", List.of(Map.of("kind", "LINK", "url", URL, "title", "Новое название"),
                Map.of("kind", "FILE", "fileKey", KEY)));
        putAs(owner, request, CAMPAIGN, id).andExpect(status().isOk());
        assertThat(texts(read(owner, id), "characterId")).containsExactly(b, a);

        var shared = json.createObjectNode().put("kind", "LINK").put("url", URL).putNull("characterId");
        request.put("materials", List.of(shared, Map.of("kind", "FILE", "fileKey", KEY, "characterId", b)));
        putAs(owner, request, CAMPAIGN, id).andExpect(status().isOk());
        var moved = read(owner, id);
        assertThat(moved.at("/0").hasNonNull("characterId")).isFalse();
        assertThat(moved.at("/1/characterId").asText()).isEqualTo(b);
        assertThat(moved.at("/1/fileKey").asText()).isEqualTo(KEY);
        assertThat(balance(owner)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from brand_video where campaign_id=?", Long.class,
                UUID.fromString(id))).isZero();
    }

    @Test
    void foreignUnknownAndOrdinaryCampaignFoldersAreRejectedWithoutDroppingTheOldList() {
        String owner = fundedCustomer(3 * MIN_BUDGET);
        String id = launch(owner).get("id").asText();
        String mine = folder(owner, id, "A");
        String otherId = launch(owner).get("id").asText();
        String foreign = folder(owner, otherId, "A");
        String ordinary = activeCampaign(owner, "Обычная", MIN_BUDGET).get("id").asText();
        var request = brand();
        request.put("materials", List.of(Map.of("kind", "LINK", "url", URL, "characterId", mine)));
        putAs(owner, request, CAMPAIGN, id).andExpect(status().isOk());
        var before = read(owner, id);
        putAs(customer(), request, CAMPAIGN, id).andExpect(status().isForbidden());
        for (var invalid : List.of(foreign, UUID.randomUUID().toString(), "bad-uuid")) {
            request.put("materials", List.of(Map.of("kind", "LINK", "url", URL, "characterId", invalid)));
            putAs(owner, request, CAMPAIGN, id).andExpect(status().isBadRequest());
            assertThat(read(owner, id)).isEqualTo(before);
        }
        request.put("brandAccounts", false);
        request.put("materials", List.of(Map.of("kind", "LINK", "url", URL, "characterId", mine)));
        putAs(owner, request, CAMPAIGN, ordinary).andExpect(status().isBadRequest());
        assertThat(read(owner, ordinary)).isEmpty();
        assertThatThrownBy(() -> jdbc.update("update campaign_material set character_id=? where campaign_id=?",
                UUID.fromString(foreign), UUID.fromString(id))).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(read(owner, id)).isEqualTo(before);
        assertThat(balance(owner)).isZero();
    }

    @Test
    void oldCustomerSessionCannotReadAssignOrRemoveFoldersAfterLosingTheRole() {
        String owner = fundedCustomer(MIN_BUDGET);
        long ownerId = meId(owner);
        String id = launch(owner).get("id").asText();
        String mine = folder(owner, id, "A");
        var request = brand();
        request.put("materials", List.of(Map.of("kind", "LINK", "url", URL, "characterId", mine)));
        jdbc.update("update users set role='CREATOR' where id=?", ownerId);
        putAs(owner, request, CAMPAIGN, id).andExpect(status().isForbidden());
        jdbc.update("update users set role='CUSTOMER' where id=?", ownerId);
        putAs(owner, request, CAMPAIGN, id).andExpect(status().isOk());
        jdbc.update("update users set role='CREATOR' where id=?", ownerId);
        getAs(owner, CAMPAIGN, id).andExpect(status().isForbidden());
        getAs(owner, "/api/campaigns").andExpect(status().isForbidden());
        request.put("materials", List.of());
        putAs(owner, request, CAMPAIGN, id).andExpect(status().isForbidden());
        jdbc.update("update users set role='CUSTOMER' where id=?", ownerId);
        assertThat(read(owner, id).at("/0/characterId").asText()).isEqualTo(mine);
    }

    @Test
    void draftKeepsDistinctAssignmentsForRepeatedLinkAndAmbiguousLegacyEditDoesNotGuess() {
        String owner = customer();
        var draft = campaign("Черновик", 0);
        draft.put("brandAccounts", true);
        draft.put("status", "DRAFT");
        String id = postAs(owner, draft, "/api/campaigns").andExpect(status().isCreated()).json().get("id").asText();
        String a = folder(owner, id, "A"), b = folder(owner, id, "B");
        draft.put("materials", List.of(Map.of("kind", "LINK", "url", URL, "characterId", a),
                Map.of("kind", "LINK", "url", URL, "characterId", b)));
        putAs(owner, draft, CAMPAIGN, id).andExpect(status().isOk());
        draft.put("materials", List.of(Map.of("kind", "LINK", "url", URL)));
        putAs(owner, draft, CAMPAIGN, id).andExpect(status().isConflict());
        assertThat(texts(read(owner, id), "characterId")).containsExactly(a, b);
        deleteAs(owner, CAMPAIGN, id).andExpect(status().isNoContent());
    }
}
