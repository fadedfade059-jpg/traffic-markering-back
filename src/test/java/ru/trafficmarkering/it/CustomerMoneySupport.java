package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Общие шаги бизнес-тестов заказчика и денег: кто я, зачисление супер-админом, остаток кошелька,
 * заполненное объявление. Контекст и база те же, что у {@link BusinessTest}.
 */
abstract class CustomerMoneySupport extends BusinessTest {

    /** Адрес TRON из примера в документации: проходит проверку формата */
    static final String TRON = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE";

    /** Минимальный бюджет объявления по умолчанию — 100 $ */
    static final long MIN_BUDGET = 100_00L;

    static final String PHOTO_KEY = "campaign-photos/it/cover.jpg";

    static final String PROOF_KEY = "transfer-proofs/it/screen.png";

    /** id пользователя по токену */
    long meId(String token) {
        return getAs(token, "/api/auth/me").andExpect(status().isOk()).json().get("id").asLong();
    }

    /** Супер-админ зачисляет пришедшие напрямую деньги (ADMIN_CREDIT) по уникальному номеру транзакции */
    JsonNode credit(long userId, long amountKopecks) {
        return postAs(superAdmin(), Map.of("amountKopecks", amountKopecks, "txId", "it-credit-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", userId)
                .andExpect(status().isCreated())
                .json();
    }

    /** Свободный остаток кошелька заказчика */
    long balance(String customerToken) {
        return wallet(customerToken).get("balanceKopecks").asLong();
    }

    JsonNode wallet(String customerToken) {
        return getAs(customerToken, "/api/wallet").andExpect(status().isOk()).json();
    }

    /** Операции кошелька заказчика: новые сверху */
    List<JsonNode> operations(String customerToken) {
        List<JsonNode> rows = new ArrayList<>();
        getAs(customerToken, "/api/wallet/operations").andExpect(status().isOk()).json().forEach(rows::add);
        return rows;
    }

    /** Заполненное объявление, которое можно запускать */
    Map<String, Object> campaign(String title, long budgetKopecks) {
        Map<String, Object> body = new HashMap<>();
        body.put("title", title);
        body.put("description", "Снять вертикальный ролик про приложение");
        body.put("photoKey", PHOTO_KEY);
        body.put("topic", "GAMES_CS_DOTA");
        body.put("ratePerThousandKopecks", 150_00L);
        body.put("budgetKopecks", budgetKopecks);
        body.put("platforms", List.of("TIKTOK", "YOUTUBE_SHORTS"));
        return body;
    }

    /** Заказчик с деньгами в кошельке */
    String fundedCustomer(long amountKopecks) {
        String token = customer();
        credit(meId(token), amountKopecks);
        return token;
    }

    /** Запущенное объявление заказчика: бюджет уходит из кошелька в резерв */
    JsonNode activeCampaign(String customerToken, String title, long budgetKopecks) {
        Map<String, Object> body = campaign(title, budgetKopecks);
        body.put("status", "ACTIVE");
        return postAs(customerToken, body, "/api/campaigns").andExpect(status().isCreated()).json();
    }

    static List<String> texts(Iterable<JsonNode> nodes, String field) {
        List<String> values = new ArrayList<>();
        nodes.forEach(node -> values.add(node.path(field).asText(null)));
        return values;
    }

    static JsonNode find(Iterable<JsonNode> nodes, String field, String value) {
        for (JsonNode node : nodes) {
            if (value.equals(node.path(field).asText(null))) {
                return node;
            }
        }
        return null;
    }
}
