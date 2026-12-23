package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.moderation.ModerationDigest;
import ru.trafficmarkering.service.moderation.ModerationTelegram;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Внешний транспорт заменён, привязка, антидубли и агрегация работают на PostgreSQL. */
class ModerationDigestBusinessTest extends BusinessTest {

    private static final String API = "/api/admin/analytics/digest";
    private static final String CONFIRM = API + "/confirm/{id}";
    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");

    @MockBean private ModerationTelegram telegram;
    @Autowired private ModerationDigest digest;
    @Autowired private ru.trafficmarkering.repository.DigestRepository subscriptions;
    private final TelegramClient client = mock(TelegramClient.class);
    private final long chat = ThreadLocalRandom.current().nextLong(1_000_000L, 1_000_000_000L);
    private final Instant ten = LocalDate.now(MSK).plusDays(1).atTime(10, 0).atZone(MSK).toInstant();

    @BeforeEach
    void botReady() {
        when(telegram.enabled()).thenReturn(true);
        when(telegram.client()).thenReturn(client);
        when(telegram.username()).thenReturn("digest_test_bot");
        when(telegram.webhookSecret()).thenReturn("digest-test");
    }

    @Test
    void oneTimeLinkNeedsBothPersonalChatAndMatchingOwnerConfirmation() {
        String admin = staff(Role.ADMIN);
        String other = staff(Role.ADMIN);
        String creator = creator();
        getAs(creator, API).andExpect(status().isForbidden());
        postAs(creator, null, API + "/start").andExpect(status().isForbidden());
        deleteAs(creator, API).andExpect(status().isForbidden());
        getAs(superAdmin(), API).andExpect(status().isOk());

        String link = start(admin);
        assertThat(read(getAs(admin, API)).path("pendingId").asText("")).isEmpty();
        webhook(chat, link);
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("подтвердите получателя"), any(), isNull());
        JsonNode pending = read(getAs(admin, API));
        String id = pending.required("pendingId").asText();
        assertThat(pending.path("pendingRecipient").asText()).isEqualTo("@ivan_test (ID " + chat + ")");
        assertThat(pending.toString()).doesNotContain(link.substring("/start digest_".length()));
        assertThat(read(getAs(other, API)).toString()).doesNotContain(id, "ivan_test");
        postAs(other, null, CONFIRM, id).andExpect(status().isConflict());
        webhook(chat + 1, link);
        verify(client, timeout(5000)).sendMessage(eq(chat + 1), contains("устарела"), any(), isNull());
        webhook(chat, "/digest");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("Подключите этот чат"), any(), isNull());
        digest.dispatch(ten);
        verify(client, never()).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());

        JsonNode active = read(postAs(admin, null, CONFIRM, id).andExpect(status().isOk()));
        assertThat(active.path("recipient").asText()).isEqualTo(pending.path("pendingRecipient").asText());
        assertThat(active.required("connected").asBoolean()).isTrue();
        assertThat(active.required("deliveryStatus").asText()).isEqualTo("NONE");
        postAs(admin, null, API + "/start").andExpect(status().isConflict());
        webhook(chat, "/digest");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("Активных привязок"), any(), isNull());
        webhook(chat, "/digest_off");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("отключена"), any(), isNull());
        assertThat(read(getAs(admin, API)).path("recipient").asText("")).isEmpty();
    }

    @Test
    void reissueInvalidatesOldLinkAndConfirmationAndDuplicateChatIsRejected() {
        String admin = staff(Role.ADMIN);
        String other = staff(Role.ADMIN);
        String stale = pending(admin);
        String current = pending(admin);
        postAs(admin, null, CONFIRM, stale).andExpect(status().isConflict());
        postAs(admin, null, CONFIRM, current).andExpect(status().isOk());
        webhook(chat, start(other));
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("Новая привязка не создана"), any(), isNull());
        verify(client, never()).sendMessage(eq(chat), contains("Сводка подключена"), any(), isNull());
        assertThat(read(getAs(other, API)).path("pendingId").asText("")).isEmpty();
        deleteAs(admin, API).andExpect(status().isNoContent());
        String conflict = pending(other);
        jdbc.update("update moderation_digest set expires_at = now() - interval '1 minute' where telegram_id = ?", chat);
        postAs(other, null, CONFIRM, conflict).andExpect(status().isConflict());
        assertThat(read(getAs(other, API)).path("pendingId").asText("")).isEmpty();
        digest.dispatch(ten);
        verify(client, never()).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
        when(telegram.username()).thenReturn(null);
        postAs(admin, null, API + "/start").andExpect(status().isServiceUnavailable());
    }

    @Test
    void simultaneousPendingInvitesOnlyAllowOneOwnerToConfirm() {
        String first = staff(Role.ADMIN);
        String second = staff(Role.ADMIN);
        String firstId = pending(first);
        String secondId = pending(second);
        postAs(first, null, CONFIRM, firstId).andExpect(status().isOk());
        postAs(second, null, CONFIRM, secondId).andExpect(status().isConflict());
        assertThat(read(getAs(second, API)).path("recipient").asText("")).isEmpty();
        deleteAs(first, API).andExpect(status().isNoContent());
        deleteAs(second, API).andExpect(status().isNoContent());
    }

    @Test
    void alreadyLinkedModeratorHasSeparateSubscriptionWithCatchUpAndDailyDedupe() {
        String admin = staff(Role.ADMIN);
        jdbc.update("""
                insert into moderator (username, telegram_id, chat_id, enabled, paused)
                values (?, ?, ?, true, true)
                """, "subscriber_" + chat, chat, chat);
        String id = pending(admin);
        postAs(admin, null, CONFIRM, id).andExpect(status().isOk());
        digest.dispatch(ten.minusSeconds(1));
        verify(client, never()).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
        digest.dispatch(ten.plus(2, ChronoUnit.HOURS));
        digest.dispatch(ten.plus(3, ChronoUnit.HOURS));
        verify(client).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
        digest.dispatch(ten.plus(1, ChronoUnit.DAYS));
        verify(client, times(2)).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());

        jdbc.update("update users set role = 'CREATOR' where id = (select user_id from moderation_digest where telegram_id = ?)", chat);
        getAs(admin, API).andExpect(status().isForbidden());
        webhook(chat, "/digest");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("Подключите этот чат"), any(), isNull());
        digest.dispatch(ten.plus(2, ChronoUnit.DAYS));
        verify(client, times(2)).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
    }

    @Test
    void telegramRetryHasACooldownAndStopsAfterSuccess() {
        String admin = staff(Role.ADMIN);
        postAs(admin, null, CONFIRM, pending(admin)).andExpect(status().isOk());
        when(client.sendMessage(eq(chat), contains("Offer ·"), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(429, "retry"))
                .thenReturn(json.createObjectNode().put("message_id", 9));
        digest.dispatch(ten);
        digest.dispatch(ten.plusSeconds(60));
        verify(client).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
        JsonNode pending = read(getAs(admin, API));
        assertThat(pending.required("deliveryStatus").asText()).isEqualTo("UNCONFIRMED");
        assertThat(pending.required("reportDay").asText()).isEqualTo(ten.atZone(MSK).toLocalDate().minusDays(1).toString());
        assertThat(pending.required("attempts").asInt()).isEqualTo(1);
        assertThat(pending.hasNonNull("retryAt")).isTrue();
        digest.dispatch(ten.plusSeconds(301));
        digest.dispatch(ten.plusSeconds(700));
        verify(client, times(2)).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
        JsonNode sent = read(getAs(admin, API));
        assertThat(sent.required("deliveryStatus").asText()).isEqualTo("SENT");
        assertThat(sent.required("attempts").asInt()).isEqualTo(2);
        assertThat(sent.hasNonNull("retryAt")).isFalse();
        deleteAs(admin, API).andExpect(status().isNoContent());
    }

    @Test
    void dateRangeOnSiteRequiresOwnConfirmationAndDoesNotConsumeDailyDelivery() {
        String admin = staff(Role.ADMIN);
        String url = API + "/send";
        var range = Map.of("from", "2024-02-28", "to", "2024-03-01");
        postAs(creator(), range, url).andExpect(status().isForbidden());
        postAs(admin, range, url).andExpect(status().isConflict());
        postAs(admin, null, CONFIRM, pending(admin)).andExpect(status().isOk());
        postAs(staff(Role.ADMIN), range, url).andExpect(status().isConflict());
        postAs(admin, Map.of("from", "2025-01-02", "to", "2025-01-01"), url).andExpect(status().isBadRequest());
        postAs(admin, Map.of("to", "2025-01-01"), url).andExpect(status().isBadRequest());
        postAs(admin, Map.of("from", "2025-01-01", "to", "2099-01-01"), url).andExpect(status().isBadRequest());
        postAs(admin, range, url).andExpect(status().isNoContent());
        verify(client).sendMessage(eq(chat), contains("28.02.2024 – 01.03.2024"), any(), isNull());
        assertThat(read(getAs(admin, API)).required("deliveryStatus").asText()).isEqualTo("NONE");
        digest.dispatch(ten);
        verify(client, times(2)).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
        deleteAs(admin, API).andExpect(status().isNoContent());
    }

    @Test
    void onlyCurrentlyLinkedSuperAdminSeesPartnerAmounts() {
        String owner = staff(Role.SUPER_ADMIN);
        long id = read(getAs(owner, "/api/auth/me")).required("id").asLong();
        String invite = pending(owner);
        postAs(owner, null, CONFIRM, invite).andExpect(status().isOk());
        assertThat(subscriptions.subscribed(chat)).isTrue();
        assertThat(subscriptions.maySeeFinance(chat)).isFalse();

        subscriptions.disable(id);
        jdbc.update("""
                insert into studio_profile (user_id, telegram_id, telegram_linked_at)
                values (?, ?, now()) on conflict (user_id) do update set
                    telegram_id = excluded.telegram_id, telegram_linked_at = excluded.telegram_linked_at
                """, id, chat);
        assertThat(subscriptions.connectLinked(chat, "owner")).isTrue();
        assertThat(subscriptions.maySeeFinance(chat)).isTrue();
        jdbc.update("update users set role = 'ADMIN' where id = ?", id);
        assertThat(subscriptions.maySeeFinance(chat)).isFalse();
        jdbc.update("update users set role = 'SUPER_ADMIN' where id = ?", id);
        jdbc.update("update studio_profile set telegram_linked_at = telegram_linked_at + interval '1 minute' where user_id = ?", id);
        assertThat(subscriptions.maySeeFinance(chat)).isFalse();
        subscriptions.disable(id);
    }

    @Test
    void linkedAdminCanSubscribeAndSelectDatesWithoutBeingAModerator() {
        String admin = staff(Role.ADMIN);
        long owner = read(getAs(admin, "/api/auth/me")).required("id").asLong();
        jdbc.update("""
                insert into studio_profile (user_id, telegram_id, telegram_linked_at)
                values (?, ?, now()) on conflict (user_id) do update set
                    telegram_id = excluded.telegram_id, telegram_linked_at = excluded.telegram_linked_at
                """, owner, chat);
        webhook(chat, "/digest");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("Подключить сводку"), any(), isNull());
        callback(chat, chat, "connect");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("Сводка подключена"), any(), isNull());
        assertThat(read(getAs(admin, API)).required("recipient").asText()).contains("ivan_test");
        webhook(chat, "/digest 01.01.2025 20.01.2025");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("01.01.2025 – 20.01.2025"), any(), isNull());
        callback(chat, chat, "7");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("за неполный день"), any(), isNull());
        callback(chat + 1, chat, "today");
        verify(client, timeout(5000)).answerCallback(any(), contains("Только в личном чате"));
        webhook(chat, "/digest 31.02.2025");
        verify(client, timeout(5000)).sendMessage(eq(chat), contains("ДД.ММ.ГГГГ"), any(), isNull());
        verify(client, times(2)).sendMessage(eq(chat), contains("Offer ·"), any(), isNull());
        deleteAs(admin, API).andExpect(status().isNoContent());
    }

    private void callback(long actor, long target, String action) {
        call(post(ModerationTelegram.WEBHOOK_PATH).header("X-Telegram-Bot-Api-Secret-Token", "digest-test"),
                null, Map.of("update_id", ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE),
                        "callback_query", Map.of("id", "sample-" + action, "data", "digest:" + action,
                                "from", Map.of("id", actor, "username", "ivan_test"),
                                "message", Map.of("message_id", 9L, "chat", Map.of("type", "private", "id", target)))))
                .andExpect(status().isOk());
    }

    private String start(String token) {
        String url = read(postAs(token, null, API + "/start").andExpect(status().isOk())).required("url").asText();
        assertThat(url).startsWith("https://t.me/digest_test_bot?start=digest_");
        return "/start " + url.split("start=")[1];
    }

    private String pending(String token) {
        webhook(chat, start(token));
        org.awaitility.Awaitility.await().until(() -> !read(getAs(token, API)).path("pendingId").asText("").isEmpty());
        return read(getAs(token, API)).path("pendingId").asText();
    }

    private void webhook(long target, String text) {
        call(post(ModerationTelegram.WEBHOOK_PATH).header("X-Telegram-Bot-Api-Secret-Token", "digest-test"),
                null, Map.of("update_id", ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE),
                        "message", Map.of("chat", Map.of("type", "private", "id", target),
                                "from", Map.of("id", target, "username", "ivan_test"), "text", text)))
                .andExpect(status().isOk());
    }
}
