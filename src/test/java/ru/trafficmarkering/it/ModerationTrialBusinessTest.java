package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.service.moderation.ModerationQueue;
import ru.trafficmarkering.service.moderation.ModerationTelegram;
import ru.trafficmarkering.service.moderation.ModerationVideoFetcher;
import ru.trafficmarkering.service.moderation.ModeratorRoster;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Реальные HTTP, очередь, вебхук и PostgreSQL. За границы приложения видео и сообщения не уходят. */
@TestPropertySource(properties = "RAILWAY_ENVIRONMENT_NAME=production")
class ModerationTrialBusinessTest extends BusinessTest {

    private static final String TESTS = "/api/superadmin/moderation/tests";
    private static final String VIDEO = "https://www.tiktok.com/@another_author/video/7412345678912345678";

    @MockBean private ModerationTelegram telegram;
    @MockBean private ModerationVideoFetcher fetcher;
    @Autowired private ModerationQueue queue;
    @Autowired private ModeratorRoster roster;

    private final TelegramClient client = mock(TelegramClient.class);
    private final long chat = ThreadLocalRandom.current().nextLong(1_000_000L, 1_000_000_000L);
    private final String username = "trial_" + chat;
    private final Map<String, Object> request = Map.of("moderatorUsername", username, "videoUrl", VIDEO, "views", 1000);
    private long moderatorId;

    @BeforeEach
    void linkedManagerOnPause() {
        moderatorId = jdbc.queryForObject("""
                insert into moderator (username, telegram_id, chat_id, paused, missed_in_row)
                values (?, ?, ?, true, 1) returning id
                """, Long.class, username, chat, chat);
        when(telegram.enabled()).thenReturn(true);
        when(telegram.client()).thenReturn(client);
        when(telegram.webhookSecret()).thenReturn("trial-test");
    }

    @Test
    void onlySuperAdminCanSubmitListOrCancel() {
        String admin = staff(Role.ADMIN);
        String options = "/api/admin/moderation/trial-options";
        JsonNode hidden = read(getAs(admin, options).andExpect(status().isOk()));
        assertThat(hidden.required("allowed").booleanValue()).isFalse();
        assertThat(hidden.required("moderators")).isEmpty();
        assertThat(hidden.path("botUsername").asText("")).isEmpty();
        assertThat(read(getAs(superAdmin(), options).andExpect(status().isOk())).required("allowed").booleanValue()).isTrue();
        postAs(admin, request, TESTS).andExpect(status().isForbidden());
        postAs(creator(), request, TESTS).andExpect(status().isForbidden());
        getAs(admin, TESTS).andExpect(status().isForbidden());
        deleteAs(admin, TESTS + "/1").andExpect(status().isForbidden());
        postAs(superAdmin(), Map.of("moderatorUsername", username, "videoUrl", VIDEO, "views", -1), TESTS)
                .andExpect(status().isBadRequest());
        postAs(superAdmin(), Map.of("moderatorUsername", username, "videoUrl", VIDEO, "views", 1,
                "statsRecordingKey", "other/recording.mp4"), TESTS).andExpect(status().isBadRequest());
    }

    @Test
    void videoAndRecordingReachTelegramAndReductionDoesNotChargeTheCampaign() {
        UUID campaign = UUID.randomUUID();
        String email = uniqueEmail("trial-customer");
        register(email, "Заказчик", Role.CUSTOMER, null);
        jdbc.update("""
                insert into campaign (id, public_id, customer_id, title, description, moderation_memo,
                                      rate_per_thousand_kopecks, budget_kopecks, status, created_at, updated_at)
                select ?, ?, id, 'Оффер', 'Публичный бриф', 'Проверить звук', 150, 100000, 'ACTIVE', now(), now()
                from users where username = ?
                """, campaign, campaign.toString().substring(0, 8), email);
        Path recording = Path.of("stats.mp4");
        Path video = Path.of("clip.mp4");
        when(fetcher.download(anyString(), anyString())).thenReturn(Optional.of(recording));
        when(fetcher.fetch(Platform.TIKTOK, VIDEO)).thenReturn(Optional.of(video));
        var clip = new TelegramClient.RichVideo(null, video);
        var stats = new TelegramClient.RichVideo(null, recording);
        when(client.sendReview(eq(chat), eq(clip), eq(stats), anyString(), any()))
                .thenReturn(new TelegramClient.RichDelivery(11L, "CLIP", "STATS"));
        when(client.editReview(eq(chat), eq(11L), eq("CLIP"), eq("STATS"), anyString())).thenReturn(true);
        when(client.sendMessage(eq(chat), anyString(), any(), eq(11L))).thenReturn(message(12));

        long id = submit(Map.of("campaignId", campaign, "moderatorUsername", username, "videoUrl", VIDEO,
                "views", 2000, "statsRecordingKey", "stats-recordings/stats.mp4"));
        verify(client).sendReview(eq(chat), eq(clip), eq(stats),
                argThat(caption -> caption.contains("Без начислений") && caption.contains("Проверить звук")
                        && caption.contains("2 — запись экрана") && !caption.contains("Публичный бриф")),
                argThat(keyboard -> keyboard != null && keyboard.toString().contains("cut:" + id)));
        verify(client, never()).sendVideo(eq(chat), any(), anyString(), anyString(), any(), any());
        verify(client, never()).sendMessage(eq(chat), anyString(), any(), any());
        assertThat(jdbc.queryForMap("select message_id, stats_message_id from moderation_assignment where id = ?", id))
                .containsEntry("message_id", 11L).containsEntry("stats_message_id", 11L);
        assertThat(latest().path("payoutKopecks").asLong()).isEqualTo(300);
        postAs(superAdmin(), request, TESTS).andExpect(status().isConflict());
        assertThat(queue.ownsActive(id, chat + 1)).isFalse();

        callback("cut:" + id, 11);
        await().untilAsserted(() -> assertThat(jdbc.queryForObject(
                "select reduction_prompt_id from moderation_assignment where id = ?", Long.class, id)).isEqualTo(12L));
        webhook(Map.of("message", Map.of(
                "message_id", 13, "text", "20% Нет звука", "from", Map.of("id", chat),
                "chat", Map.of("type", "private", "id", chat),
                "reply_to_message", Map.of("message_id", 12, "text", "Снижение выплаты"))));
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("Нет звука"), any(), isNull());
        assertThat(latest().path("payoutKopecks").asLong()).isEqualTo(300);
        callback("apply:" + id + ":13", 14);
        await().untilAsserted(() -> assertThat(latest().path("status").asText()).isEqualTo("APPROVED"));
        JsonNode result = latest();
        verify(client, timeout(5000)).editReview(eq(chat), eq(11L), eq("CLIP"), eq("STATS"),
                argThat(caption -> caption.contains("Принято со снижением на 20%") && caption.contains("Нет звука")
                        && !caption.contains("Ответьте до")));
        assertThat(result.path("payoutReductionPercent").asInt()).isEqualTo(20);
        assertThat(result.path("reason").asText()).isEqualTo("Нет звука");
        assertThat(result.path("payoutKopecks").asLong()).isEqualTo(240);
        assertThat(queue.confirmReduction(id, chat, 13).done()).isFalse();
        assertThat(jdbc.queryForObject("select spent_kopecks from campaign where id = ?", Long.class, campaign)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from application where campaign_id = ?", Long.class, campaign)).isZero();
        assertIsolated();
    }

    @Test
    void skipEndsOnlyTheAssignedTrialAndAllowsAnotherVideo() {
        when(client.sendMessage(eq(chat), contains(VIDEO), any(), isNull())).thenReturn(message(70), message(71));
        long first = submit(request);
        verify(client).sendMessage(eq(chat), contains(VIDEO),
                argThat(keys -> keys != null && keys.toString().contains("skip:" + first)), isNull());
        callback("skip:" + first, 70);
        await().untilAsserted(() -> assertThat(latest().path("status").asText()).isEqualTo("SKIPPED"));
        verify(client, timeout(5000)).deleteMessage(chat, 70);
        assertThat(queue.ownsActive(first, chat)).isFalse();
        long next = submit(request);
        assertThat(queue.skip(first, chat, 70, null).done()).isFalse();
        assertThat(queue.ownsActive(next, chat)).isTrue();
        deleteAs(superAdmin(), TESTS + "/{id}", next).andExpect(status().isNoContent());
        assertIsolated();
    }

    @Test
    void sameVideoWithoutOfferCanBeRetriedAfterRejectionAndCancelled() {
        when(client.sendMessage(eq(chat), contains(VIDEO), any(), isNull())).thenReturn(message(20), message(21));
        long first = submit(request);
        assertThat(latest().path("payoutKopecks").asLong()).isEqualTo(100);
        assertThat(queue.decide(first, chat, ApplicationStatus.REJECTED, "Нет вставки").done()).isTrue();
        assertThat(latest().path("status").asText()).isEqualTo("REJECTED");
        assertThat(latest().path("reason").asText()).isEqualTo("Нет вставки");

        long second = submit(request);
        assertThat(second).isNotEqualTo(first);
        String anotherAdmin = staff(Role.SUPER_ADMIN);
        assertThat(read(getAs(anotherAdmin, TESTS).andExpect(status().isOk()))).isEmpty();
        deleteAs(anotherAdmin, TESTS + "/{id}", second).andExpect(status().is4xxClientError());
        deleteAs(superAdmin(), TESTS + "/{id}", second).andExpect(status().isNoContent());
        assertThat(latest().path("status").asText()).isEqualTo("CANCELLED");
        assertThat(queue.decide(second, chat, ApplicationStatus.APPROVED, null).done()).isFalse();
        assertIsolated();
    }

    @Test
    void acceptedTestOnlyContributesToPersonalTrialHistory() {
        when(client.sendMessage(eq(chat), contains(VIDEO), any(), isNull())).thenReturn(message(22), message(23));
        long first = submit(request);
        assertThat(queue.decide(first, chat, ApplicationStatus.APPROVED, null).done()).isTrue();
        assertThat(latest().path("payoutKopecks").asLong()).isEqualTo(100);
        long second = submit(request);
        verify(client).sendMessage(eq(chat), argThat(text -> text.contains(VIDEO)
                && text.contains("Без начислений") && !text.contains("другому менеджеру")
                && text.contains("Открыть ролик") && text.matches("(?s).*История креатора: [1-9][0-9]* одобрено.*")),
                argThat(keys -> keys != null && keys.toString().contains("ok:" + second)), isNull());
        deleteAs(superAdmin(), TESTS + "/{id}", second).andExpect(status().isNoContent());
        assertIsolated();
    }

    @Test
    void failedDeliveryAndExpiryReleaseManagerWithoutRecordingAMiss() {
        when(client.sendMessage(eq(chat), contains(VIDEO), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(500, "Telegram недоступен"))
                .thenReturn(message(30));
        postAs(superAdmin(), request, TESTS).andExpect(status().isCreated());
        await().untilAsserted(() -> assertThat(latest().path("status").asText()).isEqualTo("FAILED"));
        long id = submit(request);
        jdbc.update("update moderation_assignment set expires_at = now() - interval '1 minute' where id = ?", id);
        queue.scheduled();
        await().untilAsserted(() -> assertThat(latest().path("status").asText()).isEqualTo("EXPIRED"));
        assertThat(queue.ownsActive(id, chat)).isFalse();
        assertIsolated();
    }

    private long submit(Map<String, Object> body) {
        JsonNode trial = read(postAs(superAdmin(), body, TESTS).andExpect(status().isCreated()));
        long id = trial.required("id").asLong();
        await().untilAsserted(() -> {
            JsonNode last = latest();
            assertThat(last.path("id").asLong()).isEqualTo(id);
            assertThat(last.path("status").asText()).isEqualTo("DELIVERED");
        });
        return id;
    }

    private JsonNode latest() {
        return read(getAs(superAdmin(), TESTS).andExpect(status().isOk())).path(0);
    }

    private void assertIsolated() {
        assertThat(roster.stats(moderatorId)).containsExactly(0, 0, 0, 0);
        assertThat(roster.decisions(username, 10)).isEmpty();
        assertThat(jdbc.queryForMap("select paused, missed_in_row from moderator where id = ?", moderatorId))
                .containsEntry("paused", true).containsEntry("missed_in_row", 1);
    }

    private JsonNode message(long id) {
        return json.createObjectNode().put("message_id", id);
    }

    private void callback(String data, long messageId) {
        webhook(Map.of("callback_query", Map.of("id", "cb-" + messageId, "data", data,
                "from", Map.of("id", chat), "message", Map.of("message_id", messageId, "chat", Map.of("id", chat, "type", "private")))));
    }

    private void webhook(Map<String, Object> update) {
        call(post(ModerationTelegram.WEBHOOK_PATH).header("X-Telegram-Bot-Api-Secret-Token", "trial-test"), null, update)
                .andExpect(status().isOk());
    }
}
