package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import ru.trafficmarkering.it.BusinessTest;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Только development. Тестовые выплаты видны создателю и не создают проводок. */
@TestPropertySource(properties = "RAILWAY_ENVIRONMENT_NAME=development")
class AdminPayoutTrialBusinessTest extends BusinessTest {
    private static final String PAYOUTS = "/api/finance/payouts";
    private static final String TRIAL = PAYOUTS + "/trial";
    private static final String DETAIL = PAYOUTS + "/{id}";

    @Autowired private ModerationBot bot;
    @MockBean private ModerationTelegram telegram;
    private final TelegramClient client = mock(TelegramClient.class);
    private final long chat = ThreadLocalRandom.current().nextLong(50_000_000_000L, 59_000_000_000L);
    private String admin;
    private long adminId;

    @BeforeEach
    void linkAdmin() {
        when(telegram.enabled()).thenReturn(true);
        when(telegram.username()).thenReturn("trial_bot");
        when(telegram.client()).thenReturn(client);
        when(client.sendMessage(eq(chat), anyString(), any(), any()))
                .thenReturn(json.createObjectNode().put("message_id", 4));
        admin = staff(Role.ADMIN);
        adminId = getAs(admin, "/api/auth/me").json().required("id").asLong();
        jdbc.update("""
                insert into studio_profile (user_id, telegram_id, telegram_linked_at)
                 values (?, ?, now()) on conflict (user_id) do update set
                 telegram_id = excluded.telegram_id, telegram_linked_at = excluded.telegram_linked_at
                """, adminId, chat);
    }

    @Test
    void testNotificationFollowsThePayoutOnlyBinding() {
        jdbc.update("insert into payout_chat_binding(user_id,telegram_id) values (?,?)", adminId, chat + 1);
        create("TON", 8650);
        new PayoutTrialAlerts(jdbc, telegram).dispatch();
        verify(client).sendMessage(eq(chat + 1), contains("ТЕСТ"), any(), any());
        verify(client, never()).sendMessage(eq(chat), anyString(), any(), any());
    }

    @Test
    void privateTrialSendsOneNotificationWithTheSameDeadlineAsTheSite() {
        var notices = new PayoutTrialAlerts(jdbc, telegram);
        var code = create("TON", 8650);
        var submitted = java.time.Instant.parse(detail(code).at("/transaction/createdAt").asText());
        var due = submitted.plus(java.time.Duration.ofHours(72));
        clearInvocations(client);
        notices.dispatch();
        notices.dispatch();
        jdbc.update("update payout_trial set approved_at=now()-interval '10 days' where public_id=?", code);
        new PayoutTrialAlerts(jdbc, telegram).dispatch();
        var text = ArgumentCaptor.forClass(String.class);
        var menu = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(chat), text.capture(), menu.capture(), isNull());
        assertThat(text.getValue()).contains(code, "ТЕСТ", "86,50 USDT", "Новая заявка",
                java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
                        .withZone(java.time.ZoneId.of("Europe/Moscow")).format(due));
        assertThat(menu.getValue().toString()).contains("pay:view:" + code, "pay:list:0").doesNotContain("pay:age:");
        verify(client, never()).sendMessage(longThat(id -> id != chat), contains(code), any(), any());
        assertThat(java.time.Instant.parse(detail(code).at("/transaction/createdAt").asText())).isEqualTo(submitted);
        assertThat(java.time.Instant.parse(detail(code).at("/transfer/dueAt").asText())).isEqualTo(due);
        String expire = button(menu.getValue(), "pay:expire:" + code);
        callback(expire);
        var expiredAt = java.time.Instant.parse(detail(code).at("/transfer/dueAt").asText());
        assertThat(expiredAt).isBeforeOrEqualTo(java.time.Instant.now());
        callback(expire);
        assertThat(java.time.Instant.parse(detail(code).at("/transfer/dueAt").asText())).isEqualTo(expiredAt);
        clearInvocations(client);
        notices.dispatch();
        verify(client, never()).sendMessage(eq(chat), contains(code), any(), any());
        assertNoPosting(code);
    }

    @Test
    void telegramTrialUsesTheSameStateAsTheSiteAndNeverOpensAWallet() {
        var before = balances();
        getAs(admin, "/api/finance/payout-bot").andExpect(status().isOk(),
                jsonPath("$.linked").value(true), jsonPath("$.trialEnabled").value(true));
        String id = create("TRC20", 8450);
        clearInvocations(client);
        bot.handle(json.valueToTree(Map.of("message", Map.of("message_id", 3, "text", "/payouts",
                "chat", privateChat(), "from", Map.of("id", chat)))));
        var queue = ArgumentCaptor.forClass(Object.class);
        verify(client, atLeastOnce()).sendMessage(eq(chat), anyString(), queue.capture(), any());
        String view = button(queue.getAllValues(), "pay:view:" + id);
        String take = button(click(view), "pay:take:" + id);
        String simulate = button(click(take), "pay:simulate:" + id + ":");
        assertThat(detail(id).at("/transfer/claimedById").asLong()).isEqualTo(adminId);
        String sent = button(click(simulate), "pay:sent:" + id + ":");
        assertState(id, "PENDING");
        String finish = button(click(sent), "pay:finish:" + id);
        assertState(id, "SENT");
        callback(finish);
        assertState(id, "CONFIRMED");
        callback(take);
        callback(sent);
        callback(finish);
        assertState(id, "CONFIRMED");
        assertThat(balances()).isEqualTo(before);
        assertNoPosting(id);
    }

    @Test
    void webSimulationChecksAssignmentRevisionAndDoesNotTouchTheLedger() {
        var before = balances();
        String id = create("BEP20", 8700);
        var old = claim(id);
        postAs(admin, old, DETAIL + "/release", id).andExpect(status().isOk());
        var current = claim(id);
        postAs(admin, old, DETAIL + "/trial-sent", id).andExpect(status().isConflict());
        postAs(admin, null, DETAIL + "/trial-confirm", id).andExpect(status().isConflict());
        assertState(id, "PENDING");
        postAs(admin, current, DETAIL + "/trial-sent", id).andExpect(status().isOk());
        assertState(id, "SENT");
        postAs(admin, null, DETAIL + "/trial-confirm", id).andExpect(status().isOk());
        assertState(id, "CONFIRMED");
        assertThat(balances()).isEqualTo(before);
        assertNoPosting(id);
    }

    @Test
    void onlyCreatorOfTheTrialCanSeeClaimAndRejectIt() {
        String other = staff(Role.ADMIN);
        postAs(creator(), Map.of("network", "TON"), TRIAL).andExpect(status().isForbidden());
        postAs(customer(), Map.of("network", "TON"), TRIAL).andExpect(status().isForbidden());
        String id = create("TON", 8650);
        var rows = getAs(admin, PAYOUTS).andExpect(status().isOk()).json();
        assertThat(rows).anyMatch(row -> id.equals(row.path("publicId").asText()) && row.path("trial").asBoolean());
        assertThat(getAs(other, PAYOUTS).andExpect(status().isOk()).json().findValuesAsText("publicId"))
                .doesNotContain(id);
        assertThat(getAs(other, DETAIL, id).status()).isIn(403, 404);
        assertThat(postAs(other, null, DETAIL + "/claim", id).status()).isIn(403, 404);
        var reason = Map.of("reason", "Завершить учебную проверку");
        assertThat(postAs(other, reason, DETAIL + "/reject", id).status()).isIn(403, 404);
        postAs(admin, reason, DETAIL + "/reject", id).andExpect(status().isOk());
        assertState(id, "REJECTED");
        assertNoPosting(id);
        assertThat(create("TON", 8650)).isNotEqualTo(id);
    }

    @Test
    void simultaneousSubmissionsCreateJustOneOpenTrialForThisTester() throws Exception {
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                go.await();
                return postAs(admin, Map.of("network", "TRC20"), TRIAL).status();
            });
            var b = pool.submit(() -> {
                go.await();
                return postAs(admin, Map.of("network", "TON"), TRIAL).status();
            });
            go.countDown();
            assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
    }

    private String create(String network, long net) {
        return postAs(admin, Map.of("network", network), TRIAL)
                .andExpect(status().isOk(), jsonPath("$.transfer.trial").value(true),
                        jsonPath("$.transfer.network").value(network),
                        jsonPath("$.transfer.transferKopecks").value(net),
                        jsonPath("$.transaction.status").value("PENDING"),
                        jsonPath("$.transaction.publicId").isNotEmpty()).json().at("/transaction/publicId").asText();
    }

    private Map<String, String> claim(String id) {
        String version = postAs(admin, null, DETAIL + "/claim", id)
                .andExpect(status().isOk(), jsonPath("$.transfer.claimedAt").isNotEmpty())
                .json().at("/transfer/claimedAt").asText();
        return Map.of("claimedAt", version);
    }

    private JsonNode detail(String id) {
        return getAs(admin, DETAIL, id).andExpect(status().isOk(),
                jsonPath("$.transfer.trial").value(true)).json();
    }

    private void assertState(String id, String expected) {
        assertThat(detail(id).at("/transaction/status").asText()).isEqualTo(expected);
    }

    private List<Long> balances() {
        return jdbc.queryForList("select balance_kopecks from wallet where user_id = ?", Long.class, adminId);
    }

    private void assertNoPosting(String id) {
        assertThat(jdbc.queryForObject("select count(*) from wallet_transaction where public_id = ?",
                Long.class, id)).isZero();
    }

    private Map<String, Object> privateChat() {
        return Map.of("id", chat, "type", "private");
    }

    private void callback(String data) {
        bot.handle(json.valueToTree(Map.of("callback_query", Map.of("id", UUID.randomUUID().toString(),
                "from", Map.of("id", chat), "data", data,
                "message", Map.of("chat", privateChat(), "message_id", 4)))));
    }

    private Object click(String data) {
        clearInvocations(client);
        callback(data);
        var markup = ArgumentCaptor.forClass(Object.class);
        verify(client).editMessage(eq(chat), eq(4L), anyString(), markup.capture());
        return markup.getValue();
    }

    private String button(Object markup, String prefix) {
        JsonNode keyboard = json.valueToTree(markup);
        assertThat(keyboard.findValuesAsText("url")).isEmpty();
        return keyboard.findValuesAsText("callback_data").stream().filter(data -> data.startsWith(prefix))
                .findFirst().orElseThrow(() -> new AssertionError("Нет кнопки " + prefix + " в " + markup));
    }
}
