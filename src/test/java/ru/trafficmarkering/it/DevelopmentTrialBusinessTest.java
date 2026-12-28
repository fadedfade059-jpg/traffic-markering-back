package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.moderation.ModerationTelegram;
import ru.trafficmarkering.service.moderation.ModerationVideoFetcher;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = {
        "RAILWAY_ENVIRONMENT_NAME=development",
        "offer.delivery.test-chats=690005001",
        "TOPGIFT_CAMPAIGN_IDS=35cf980e-5976-4617-948e-ed859bb63163",
        "TOPGIFT_BRIDGE_KEY=" + TopgiftRegistryBusinessTest.KEY
})
class DevelopmentTrialBusinessTest extends BusinessTest {

    private static final String TESTS = "/api/superadmin/moderation/tests";
    private static final String OPTIONS = "/api/admin/moderation/trial-options";
    private static final String ROSTER = "/api/superadmin/moderators";

    @MockBean private ModerationTelegram telegram;
    @MockBean private ModerationVideoFetcher fetcher;

    @Test
    void botDuplicateIsVisibleToTestAdminWithoutScrapingOrSendingAnyVideo() {
        String admin = staff(Role.ADMIN);
        when(telegram.enabled()).thenReturn(true);
        var item = Map.of("platform", "TIKTOK", "publicationId", "7111111111111111222",
                "publishedAt", java.time.Instant.now().minusSeconds(10).toString());
        call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/integrations/topgift/claim")
                        .header("X-Topgift-Key", TopgiftRegistryBusinessTest.KEY), null,
                Map.of("requestId", "test-bot-trial", "posts", java.util.List.of(item))).andExpect(status().isOk());
        var body = Map.of("campaignId", "35cf980e-5976-4617-948e-ed859bb63163", "moderatorUsername", "demo_mod",
                "videoUrl", "https://www.tiktok.com/@demo/video/7111111111111111222?share=123");
        var response = read(postAs(admin, body, TESTS).andExpect(status().isConflict()));
        assertThat(response.path("message").asText()).contains("уже подан в TopGift");
        assertThat(read(getAs(admin, TESTS))).isEmpty();
    }

    @Test
    void adminCanChooseRecipientAndManageOnlyOwnTrials() {
        String admin = staff(Role.ADMIN);
        String other = staff(Role.ADMIN);
        long chat = 690005001L;
        String username = "dev_" + chat;
        jdbc.update("""
                insert into moderator (username, telegram_id, chat_id, enabled, paused)
                values (?, ?, ?, true, true), (?, null, null, true, false), (?, null, null, false, false)
                """, username, chat, chat, username + "_new", username + "_off");
        jdbc.update("""
                insert into moderator (username, telegram_id, chat_id, enabled, paused)
                values (?, ?, ?, true, true)
                """, username + "_deny", chat + 1, chat + 1);
        var client = mock(TelegramClient.class);
        when(telegram.enabled()).thenReturn(true);
        when(telegram.username()).thenReturn("trial_bot");
        when(telegram.client()).thenReturn(client);
        when(client.sendMessage(eq(chat), contains("Без начислений"), any(), isNull()))
                .thenReturn(json.createObjectNode().put("message_id", 77));

        JsonNode options = read(getAs(admin, OPTIONS).andExpect(status().isOk()));
        assertThat(options.required("allowed").asBoolean()).isTrue();
        assertThat(options.required("botUsername").asText()).isEqualTo("trial_bot");
        JsonNode recipient = findRecipient(options, username);
        assertThat(recipient.size()).isEqualTo(2);
        assertThat(recipient.required("busy").asBoolean()).isFalse();
        assertThat(options.toString()).doesNotContain(username + "_new", username + "_off");

        assertThat(options.toString()).doesNotContain(username + "_deny");
        var denied = Map.of("videoUrl", "https://youtu.be/abcd1234", "moderatorUsername", username + "_deny", "views", 1000);
        postAs(admin, denied, TESTS).andExpect(status().isForbidden());
        assertThat(read(getAs(admin, TESTS))).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(client);
        var body = Map.of("videoUrl", "https://youtu.be/abcd1234", "moderatorUsername", username, "views", 1000);
        long id = read(postAs(admin, body, TESTS).andExpect(status().isCreated())).required("id").asLong();
        await().untilAsserted(() -> assertThat(read(getAs(admin, TESTS).andExpect(status().isOk()))
                .path(0).path("status").asText()).isEqualTo("DELIVERED"));
        assertThat(findRecipient(read(getAs(admin, OPTIONS)), username).required("busy").asBoolean()).isTrue();
        assertThat(read(getAs(other, TESTS).andExpect(status().isOk()))).isEmpty();
        deleteAs(other, TESTS + "/{id}", id).andExpect(status().isNotFound());
        deleteAs(admin, TESTS + "/{id}", id).andExpect(status().isNoContent());
        assertThat(read(getAs(admin, TESTS)).path(0).required("status").asText()).isEqualTo("CANCELLED");
        assertThat(findRecipient(read(getAs(admin, OPTIONS)), username).required("busy").asBoolean()).isFalse();
    }

    @Test
    void noAccessToRosterOrDecisionLogAndNoTrialsForCreators() {
        String admin = staff(Role.ADMIN);
        getAs(admin, ROSTER).andExpect(status().isForbidden());
        getAs(admin, ROSTER + "/decisions").andExpect(status().isForbidden());
        putAs(admin, Map.of("usernames", java.util.List.of()), ROSTER).andExpect(status().isForbidden());
        patchAs(admin, Map.of("active", true), ROSTER + "/manager").andExpect(status().isForbidden());
        String creator = creator();
        getAs(creator, OPTIONS).andExpect(status().isForbidden());
        postAs(creator, Map.of(), TESTS).andExpect(status().isForbidden());
        getAs(creator, TESTS).andExpect(status().isForbidden());
        deleteAs(creator, TESTS + "/1").andExpect(status().isForbidden());
        assertThat(read(getAs(superAdmin(), OPTIONS).andExpect(status().isOk())).required("allowed").asBoolean()).isTrue();
    }

    private static JsonNode findRecipient(JsonNode options, String username) {
        for (JsonNode recipient : options.required("moderators")) {
            if (username.equals(recipient.required("username").asText())) {
                return recipient;
            }
        }
        throw new AssertionError("Нет получателя " + username);
    }
}
