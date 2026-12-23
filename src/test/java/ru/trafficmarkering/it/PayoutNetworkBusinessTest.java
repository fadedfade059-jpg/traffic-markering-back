package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PayoutNetworkBusinessTest extends CustomerMoneySupport {

    private static final String PAYOUTS = "/api/earnings/payouts";
    private static final String BEP = "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed";
    private static final String TON = "UQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff-W72r5gqPuwA";

    private record Quote(String network, String address, long fee, long net, String destination) {
    }

    @Test
    void advertisedFeesAndRoundedNetAgreeForCreatorAndFinanceAndCancelRestoresGross() {
        String creator = creator();
        credit(meId(creator), 10_005L);
        String finance = staff(Role.FINANCE_MANAGER);
        JsonNode networks = getAs(creator, "/api/earnings").andExpect(status().isOk()).json().path("payoutNetworks");
        assertThat(networks).hasSize(3);
        for (Quote q : List.of(new Quote("TRC20", TRON, 550L, 8_454L, "TRON"),
                new Quote("BEP20", BEP, 300L, 8_704L, "BEP20"),
                new Quote("TON", TON, 350L, 8_654L, "TON"))) {
            assertThat(find(networks, "network", q.network()).get("networkFeeKopecks").asLong()).isEqualTo(q.fee());
            JsonNode detail = postAs(creator, Map.of("network", q.network(), "walletAddress", q.address(),
                            "amountKopecks", 10_005L, "expectedTransferKopecks", q.net()), PAYOUTS)
                    .andExpect(status().isCreated()).json();
            String publicId = detail.at("/transaction/publicId").asText();
            assertThat(detail.at("/transaction/amountKopecks").asLong()).isEqualTo(-10_005L);
            assertThat(detail.at("/transaction/destination/kind").asText()).isEqualTo(q.destination());
            assertThat(detail.at("/transfer/commissionKopecks").asLong()).isEqualTo(1_001L);
            assertThat(detail.at("/transfer/walletAddress").asText()).isEqualTo(q.address());
            assertThat(detail.at("/transfer/transferKopecks").asLong()).isEqualTo(q.net());
            assertThat(detail.at("/transfer/tronAddress").asText(null)).isEqualTo(q.network().equals("TRC20") ? TRON : null);

            JsonNode payout = getAs(finance, "/api/finance/operations/{id}", publicId)
                    .andExpect(status().isOk()).json().path("transfer");
            assertThat(payout.get("network").asText()).isEqualTo(q.network());
            assertThat(payout.get("walletAddress").asText()).isEqualTo(q.address());
            assertThat(payout.get("networkFeeKopecks").asLong()).isEqualTo(q.fee());
            assertThat(payout.get("transferKopecks").asLong()).isEqualTo(q.net());
            JsonNode row = find(getAs(finance, "/api/finance/payouts").json(), "publicId", publicId);
            assertThat(row.get("network").asText()).isEqualTo(q.network());
            assertThat(row.get("transferKopecks").asLong()).isEqualTo(q.net());
            assertThat(row.get("networkFeeKopecks").asLong()).isEqualTo(q.fee());
            Instant due = Instant.parse(row.get("createdAt").asText()).plus(Duration.ofHours(72));
            assertThat(Instant.parse(row.get("dueAt").asText())).isEqualTo(due);
            assertThat(Instant.parse(payout.get("dueAt").asText())).isEqualTo(due);
            assertThat(row.get("status").asText()).isEqualTo("PENDING");

            getAs(creator, "/api/earnings").andExpect(jsonPath("$.balanceKopecks").value(0))
                    .andExpect(jsonPath("$.reservedKopecks").value(10_005));
            postAs(creator, null, PAYOUTS + "/{id}/cancel", publicId).andExpect(status().isOk());
            JsonNode cancelled = getAs(creator, "/api/earnings/operations/{id}", publicId)
                    .andExpect(status().isOk()).json();
            assertThat(cancelled.at("/transaction/status").asText()).isEqualTo("CANCELLED");
            assertThat(Instant.parse(cancelled.at("/transfer/dueAt").asText())).isEqualTo(due);
            getAs(creator, "/api/earnings").andExpect(jsonPath("$.balanceKopecks").value(10_005))
                    .andExpect(jsonPath("$.reservedKopecks").value(0));
        }
    }

    @Test
    void staleFormOrQuoteUnknownNetworkAndIncompatibleAddressCannotReserveMoney() {
        String creator = creator();
        credit(meId(creator), 10_000L);
        postAs(creator, Map.of("tronAddress", TRON, "amountKopecks", 10_000L), PAYOUTS)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString("Обновите")));
        postAs(creator, Map.of("network", "TRC20", "walletAddress", TRON, "amountKopecks", 10_000L), PAYOUTS)
                .andExpect(status().isBadRequest());
        postAs(creator, Map.of("network", "TRC20", "walletAddress", TRON, "amountKopecks", 10_000L,
                        "expectedTransferKopecks", 9_000L), PAYOUTS)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString("изменилась")));
        postAs(creator, Map.of("network", "TRC20", "walletAddress", TRON,
                        "amountKopecks", 10_000.5, "expectedTransferKopecks", 8_450L), PAYOUTS)
                .andExpect(status().isBadRequest());
        postAs(creator, Map.of("network", "TRC20", "walletAddress", TRON,
                        "amountKopecks", 10_000L, "expectedTransferKopecks", 8_450.5), PAYOUTS)
                .andExpect(status().isBadRequest());
        for (Object network : List.of("ERC20", 0, "0", "BEP20", "TON")) {
            postAs(creator, Map.of("network", network, "walletAddress", TRON, "amountKopecks", 10_000L,
                            "expectedTransferKopecks", 8_450L), PAYOUTS)
                    .andExpect(status().isBadRequest());
        }
        postAs(creator, Map.of("network", "TON", "walletAddress", TON, "tronAddress", TRON,
                        "amountKopecks", 10_000L, "expectedTransferKopecks", 8_650L), PAYOUTS)
                .andExpect(status().isBadRequest());
        getAs(creator, "/api/earnings").andExpect(jsonPath("$.balanceKopecks").value(10_000))
                .andExpect(jsonPath("$.reservedKopecks").value(0));
    }
}
