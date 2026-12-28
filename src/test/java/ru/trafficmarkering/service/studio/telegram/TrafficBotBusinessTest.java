package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import ru.trafficmarkering.it.BusinessTest;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Настоящие обработчики бота, авторизация и PostgreSQL. Подменяем только исходящие вызовы Telegram. */
@TestPropertySource(properties = {"studio.telegram.bot-token=test-token", "studio.telegram.register-webhook=false"})
class TrafficBotBusinessTest extends BusinessTest {

    @MockBean private TelegramClient client;
    @Autowired private StudioBot bot;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startLinkCountsOneClickAndOnlyAttributesAnOptedInRegistration(boolean allow) {
        String code = postAs(superAdmin(), Map.of("name", "Запуск " + UUID.randomUUID()), "/api/admin/traffic-links")
                .andExpect(status().isCreated()).json().required("code").asText();
        long id = ThreadLocalRandom.current().nextLong(30_000_000_000L, 39_000_000_000L);
        Map<String, Object> chat = Map.of("id", id, "type", "private");
        Map<String, Object> from = Map.of("id", id, "first_name", "Гость");
        bot.handle(json.valueToTree(Map.of("update_id", 1921, "message", Map.of(
                "message_id", 2, "date", 1760000000, "chat", chat, "from", from, "text", "/start src_" + code))));
        var consent = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(id), contains("связать новую регистрацию"), consent.capture(), isNull());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM telegram_auth WHERE telegram_id = ?", Long.class, id))
                .isZero();
        JsonNode consentMarkup = json.valueToTree(consent.getValue());
        String answer = consentMarkup.findValuesAsText("callback_data").get(allow ? 0 : 1);
        bot.handle(callback(chat, from, consentMarkup, answer));
        var roles = ArgumentCaptor.forClass(Object.class);
        verify(client).editMessage(eq(id), eq(3L), contains("не привязан"), roles.capture());
        JsonNode roleMarkup = json.valueToTree(roles.getValue());
        String role = roleMarkup.findValuesAsText("callback_data").stream()
                .filter(s -> s.endsWith(allow ? ":cu" : ":cr")).findFirst().orElseThrow();
        JsonNode signup = callback(chat, from, roleMarkup, role);
        bot.handle(signup);
        bot.handle(signup);

        assertThat(jdbc.queryForObject("SELECT role FROM users WHERE username = ?", String.class, "tg:" + id))
                .isEqualTo(allow ? "CUSTOMER" : "CREATOR");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM traffic_visit WHERE code = ?", Long.class, code)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM traffic_registration r JOIN traffic_visit v USING (event_id)
                JOIN users u ON u.id = r.user_id
                WHERE v.code = ? AND u.username = ? AND r.via_telegram AND r.role = u.role
                """, Long.class, code, "tg:" + id)).isEqualTo(allow ? 1L : 0L);
    }

    private JsonNode callback(Map<String, Object> chat, Map<String, Object> from, JsonNode markup, String data) {
        return json.valueToTree(Map.of("callback_query", Map.of(
                "id", UUID.randomUUID().toString(), "from", from, "data", data,
                "message", Map.of("chat", chat, "message_id", 3, "reply_markup", markup))));
    }
}
