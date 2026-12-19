package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReferralAnalyticsBusinessTest extends CustomerMoneySupport {
    private static final String API = "/api/admin/analytics/referrals";

    @Test
    void activationBelongsToOnePersonAndRewardsToSeparateOperations() {
        String finance = staff(Role.FINANCE_MANAGER);
        String admin = staff(Role.ADMIN);
        String partner = customer();
        String code = postAs(partner, null, "/api/partner").andExpect(status().isOk()).json().required("code").asText();
        String name = "Партнёр Северный";
        String invited = register(uniqueEmail("referral-private"), name, Role.CUSTOMER, code);
        long userId = meId(invited);
        String source = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String label = "Промо " + source;
        UUID event = UUID.randomUUID();
        jdbc.update("INSERT INTO traffic_link (code,name,name_key) VALUES (?,?,?)", source, label, source);
        jdbc.update("INSERT INTO traffic_visit (event_id,code) VALUES (?,?)", event, source);
        jdbc.update("""
                INSERT INTO traffic_registration(event_id,user_id,role,registered_at,via_telegram)
                VALUES (?,?,'CUSTOMER',now(),false)
                """, event, userId);
        assertThat(counts(admin, label).required("activated").asInt()).isZero();

        for (int i = 0; i < 2; i++) {
            String id = postAs(invited, Map.of("amountKopecks", 100_000L), "/api/wallet/top-ups")
                    .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
            postAs(finance, null, "/api/finance/top-ups/{id}/confirm", id).andExpect(status().isOk());
        }
        JsonNode counts = counts(superAdmin(), label);
        assertThat(counts.required("registered").asLong()).isOne();
        assertThat(counts.required("activated").asLong()).isOne();
        assertThat(counts.required("rewardedPeople").asLong()).isOne();
        assertThat(counts.required("rewards").asLong()).isEqualTo(2);
        assertThat(counts.at("/money/commissionKopecks").asLong()).isEqualTo(20_000);
        assertThat(counts.at("/money/rewardKopecks").asLong()).isEqualTo(1_000);
        assertThat(counts.at("/money/netKopecks").asLong()).isEqualTo(19_000);

        JsonNode publicCounts = counts(admin, label);
        assertThat(publicCounts.required("activated").asInt()).isOne();
        assertThat(publicCounts.has("money")).isFalse();
        String report = getAs(admin, API).andExpect(status().isOk()).body();
        assertThat(report).doesNotContain(name, "\"rates\"", "\"offers\"", "Kopecks", "\"money\"");
        getAs(admin, API + "?days=366").andExpect(status().isBadRequest());
        getAs(partner, API).andExpect(status().isForbidden());

        // Обновление источника не должно менять суммы в финансовом отчёте.
        jdbc.update("DELETE FROM traffic_registration WHERE user_id = ?", userId);
        JsonNode aggregate = getAs(superAdmin(), API).andExpect(status().isOk()).json();
        assertThat(aggregate.path("sources").toString()).doesNotContain(label);
        assertThat(aggregate.at("/total/money/rewardKopecks").asLong()).isGreaterThanOrEqualTo(1_000);
    }

    private JsonNode counts(String token, String source) {
        for (JsonNode row : getAs(token, API + "?days=7").andExpect(status().isOk()).json().required("sources")) {
            if (source.equals(row.path("source").asText())) {
                return row.required("counts");
            }
        }
        throw new AssertionError("Нет источника " + source);
    }
}
