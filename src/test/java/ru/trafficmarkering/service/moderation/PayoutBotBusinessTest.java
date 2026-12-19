package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import ru.trafficmarkering.it.BusinessTest;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Заявка с сайта, проверка в личном чате и результат в обоих кабинетах. Внешние вызовы заменены. */
class PayoutBotBusinessTest extends BusinessTest {

    @Autowired private ModerationBot bot;
    @Autowired private PayoutDesk desk;
    @Autowired private PayoutWalletLinks preview;
    @MockBean private ModerationTelegram telegram;
    @MockBean private PayoutProofStorage proofs;
    private final TelegramClient client = mock(TelegramClient.class);
    private final long chat = ThreadLocalRandom.current().nextLong(40_000_000_000L, 49_000_000_000L);
    private final String txId = UUID.randomUUID().toString().replace("-", "").repeat(2);
    private final String proof = "transfer-proofs/" + UUID.randomUUID() + ".jpg";
    private String creator;
    private String finance;
    private long managerId;
    private String id;

    @BeforeEach
    void prepare() {
        when(telegram.enabled()).thenReturn(true);
        when(telegram.client()).thenReturn(client);
        when(client.sendMessage(eq(chat), anyString(), any(), any()))
                .thenReturn(json.createObjectNode().put("message_id", 1234));
        when(proofs.store(any())).thenReturn(proof);
        finance = staff(Role.FINANCE_MANAGER);
        managerId = getAs(finance, "/api/auth/me").json().required("id").asLong();
        jdbc.update("""
                insert into studio_profile (user_id, telegram_id, telegram_linked_at)
                values (?, ?, now()) on conflict (user_id) do update set
                telegram_id = excluded.telegram_id, telegram_linked_at = excluded.telegram_linked_at
                """, managerId, chat);
        creator = creator();
        long owner = getAs(creator, "/api/auth/me").json().required("id").asLong();
        postAs(superAdmin(), Map.of("amountKopecks", 10_000L, "txId", "credit-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", owner).andExpect(status().isCreated());
        id = postAs(creator, Map.of("network", "TRC20", "walletAddress", "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE",
                        "amountKopecks", 10_000L, "expectedTransferKopecks", 8_450L), "/api/earnings/payouts")
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        // Первая страница очереди в общей тестовой базе независимо от порядка запуска классов.
        jdbc.update("update wallet_transaction set created_at = now() - interval '6 days' where public_id = ?", id);
    }

    @Test
    void noTrialOutsideDevelopmentEvenWithFinanceRights() {
        getAs(finance, "/api/finance/payout-bot").andExpect(status().isOk(),
                org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.trialEnabled").value(false));
        postAs(finance, Map.of("network", "TRC20"), "/api/finance/payouts/trial").andExpect(status().isNotFound());
        postAs(finance, null, "/api/finance/payouts/{id}/trial-confirm", id).andExpect(status().isNotFound());
        assertThat(operation().at("/transaction/status").asText()).isEqualTo("PENDING");
    }

    @Test
    void onlyOwnerCanConfirmAndReplayingTheButtonDoesNotSendTwice() {
        String confirm = prepareConfirmation("/payouts");
        callback(chat + 1, confirm);
        assertThat(operation().at("/transaction/status").asText()).isEqualTo("PENDING");
        callback(chat, confirm);
        JsonNode sent = operation();
        assertThat(sent.at("/transaction/status").asText()).isEqualTo("SENT");
        assertThat(sent.at("/transfer/txId").asText()).isEqualTo(txId);
        assertThat(sent.at("/transfer/proofs/0/key").asText()).isEqualTo(proof);
        assertThat(sent.at("/transfer/transferKopecks").asLong()).isEqualTo(8_450);
        callback(chat, confirm);
        JsonNode visible = getAs(creator, "/api/earnings/operations/{id}", id).andExpect(status().isOk()).json();
        assertThat(visible.at("/transaction/status").asText()).isEqualTo("SENT");
        assertThat(visible.at("/transfer/sentAt")).isEqualTo(sent.at("/transfer/sentAt"));
        assertThat(visible.at("/transfer/txId").asText()).isEqualTo(txId);
        assertThat(visible.at("/transfer/proofs").size()).isOne();
        verify(proofs).store(any());
    }

    @Test
    void adminCanProcessAnotherCreatorsPayoutAndLosesAccessAfterDemotion() {
        jdbc.update("update users set role = 'ADMIN' where id = ?", managerId);
        String confirm = prepareConfirmation("/payouts");
        jdbc.update("update users set role = 'CREATOR' where id = ?", managerId);
        callback(chat, confirm);
        assertThat(getAs(creator, "/api/earnings/operations/{id}", id).json().at("/transaction/status").asText())
                .isEqualTo("PENDING");
        jdbc.update("update users set role = 'ADMIN' where id = ?", managerId);
        callback(chat, confirm);
        assertThat(getAs(creator, "/api/earnings/operations/{id}", id).json().at("/transaction/status").asText())
                .isEqualTo("SENT");
    }

    @Test
    void removingTheTelegramLinkInvalidatesTheConfirmationButton() {
        String confirm = prepareConfirmation("/start payouts");
        jdbc.update("update studio_profile set telegram_linked_at = null where user_id = ?", managerId);
        callback(chat, confirm);
        JsonNode pending = operation();
        assertThat(pending.at("/transaction/status").asText()).isEqualTo("PENDING");
        assertThat(pending.at("/transfer/txId").asText("")).isEmpty();
        assertThat(pending.at("/transfer/proofs").size()).isZero();
    }

    @Test
    void walletDraftIsPreviewOnlyOnDevelopmentAndProductionTicketIsSingleUseAndRevocable() {
        callback(chat, "pay:take:" + id);
        var card = desk.card(desk.actor(chat), id);
        assertThat(preview.issue(chat, card)).isEmpty();
        callback(chat, "pay:wallet:" + id + ":" + card.revision());
        verify(client).editMessage(eq(chat), eq(4L), contains("Тестовая среда"), any());
        when(telegram.webhookUrl()).thenReturn("https://example.test/api/telegram/moderation/webhook");
        var links = new PayoutWalletLinks(jdbc, desk, telegram, "production");
        UUID obsolete = ticket(links.issue(chat, card).orElseThrow());
        UUID valid = ticket(links.issue(chat, card).orElseThrow());
        assertThat(links.consume(obsolete)).isEmpty();
        assertThat(links.consume(valid).orElseThrow().toString()).endsWith("&amount=84.50");
        assertThat(links.consume(valid)).isEmpty();
        UUID expired = ticket(links.issue(chat, card).orElseThrow());
        jdbc.update("update payout_wallet_ticket set issued_at = now() - interval '3 minutes' where token = ?", expired);
        assertThat(links.consume(expired)).isEmpty();
        UUID released = ticket(links.issue(chat, card).orElseThrow());
        callback(chat, "pay:free:" + id + ":" + card.revision());
        callback(chat, "pay:release:" + id + ":" + card.revision());
        assertThat(desk.card(desk.actor(chat), id).owner()).isNull();
        assertThat(links.consume(released)).isEmpty();
        callback(chat, "pay:take:" + id);
        callback(chat, "pay:release:" + id + ":" + card.revision());
        assertThat(desk.card(desk.actor(chat), id).owner()).isEqualTo(managerId);
        assertThat(operation().at("/transaction/status").asText()).isEqualTo("PENDING");
    }

    private UUID ticket(String link) {
        assertThat(link).startsWith("https://example.test/api/public/payout-wallet/");
        return UUID.fromString(link.substring(link.lastIndexOf('/') + 1));
    }

    private String prepareConfirmation(String command) {
        bot.handle(json.valueToTree(Map.of("message", Map.of("message_id", 3, "text", command,
                "chat", privateChat(), "from", Map.of("id", chat)))));
        var queue = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(chat), anyString(), queue.capture(), any());
        callback(chat, button(queue, "pay:view:" + id));
        var card = ArgumentCaptor.forClass(Object.class);
        verify(client).editMessage(eq(chat), eq(4L), anyString(), card.capture());
        String take = button(card, "pay:take:" + id);
        clearInvocations(client);
        callback(chat, take);
        assertThat(operation().at("/transfer/claimedById").asLong()).isEqualTo(managerId);
        verify(client).editMessage(eq(chat), eq(4L), anyString(), card.capture());
        clearInvocations(client);
        callback(chat, button(card, "pay:send:" + id + ":"));
        var prompt = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(chat), anyString(), prompt.capture(), any());
        assertThat(json.valueToTree(prompt.getValue()).path("force_reply").asBoolean()).isTrue();
        clearInvocations(client);

        JsonNode reply = json.valueToTree(Map.of("message", Map.of("message_id", 1235,
                "chat", privateChat(), "from", Map.of("id", chat), "reply_to_message", Map.of("message_id", 1234),
                "caption", txId, "photo", List.of(Map.of("file_id", "proof")))));
        bot.handle(reply);
        verify(proofs).store(reply.required("message"));
        var confirmation = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(chat), anyString(), confirmation.capture(), any());
        assertThat(operation().at("/transaction/status").asText()).isEqualTo("PENDING");
        return button(confirmation, "pay:confirm:");
    }

    private String button(ArgumentCaptor<Object> markup, String prefix) {
        return json.valueToTree(markup.getValue()).findValuesAsText("callback_data").stream()
                .filter(data -> data.startsWith(prefix)).findFirst()
                .orElseThrow(() -> new AssertionError("Нет кнопки " + prefix + " в " + markup.getValue()));
    }

    private JsonNode operation() {
        return getAs(superAdmin(), "/api/finance/operations/{id}", id).andExpect(status().isOk()).json();
    }

    private Map<String, Object> privateChat() {
        return Map.of("id", chat, "type", "private");
    }

    private void callback(long actor, String data) {
        bot.handle(json.valueToTree(Map.of("callback_query", Map.of(
                "id", UUID.randomUUID().toString(), "from", Map.of("id", actor), "data", data,
                "message", Map.of("chat", privateChat(), "message_id", 4)))));
    }
}
