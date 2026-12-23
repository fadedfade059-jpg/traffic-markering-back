package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.task.EarningsCreditTask;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PayoutFundingBusinessTest extends CreatorFlowSupport {

    @Autowired private EarningsCreditTask earnings;

    private static final String REQUESTS = "/api/earnings/payouts";
    private static final String SPLIT = """
            select f.amount_kopecks from payout_funding f
              join earning_source s on s.credit_id = f.credit_id
              join wallet_transaction t on t.id = f.payout_id
             where t.public_id = ? and s.application_id = ?
            """;

    @Test
    void multipleVideosAndOutOfOrderRefundsKeepFundingButEachRequestStartsItsOwnClock() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        Instant earlier = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofDays(12));
        Instant later = earlier.plus(Duration.ofDays(3));
        UUID a = earn(customer, creator, earlier);
        UUID b = earn(customer, creator, later);
        // Обновление ролика после начисления не меняет источник средств.
        jdbc.update("update application set moderated_at = now() where id = ?", a);
        String first = request(creator, 200_000L, earlier);
        String mixed = request(creator, 200_000L, earlier);
        assertThat(jdbc.queryForObject(SPLIT, Long.class, mixed, a)).isEqualTo(100_000L);
        assertThat(jdbc.queryForObject(SPLIT, Long.class, mixed, b)).isEqualTo(100_000L);

        postAs(creator.token(), null, REQUESTS + "/{id}/cancel", first).andExpect(status().isOk());
        String restored = request(creator, 200_000L, earlier);
        assertThat(jdbc.queryForObject(SPLIT, Long.class, restored, a)).isEqualTo(200_000L);
        String tail = request(creator, 200_000L, later);
        assertThat(jdbc.queryForObject(SPLIT, Long.class, tail, b)).isEqualTo(200_000L);

        postAs(staff(Role.FINANCE_MANAGER), Map.of("reason", "Тест возврата"),
                "/api/finance/operations/{id}/reject", mixed).andExpect(status().isOk());
        request(creator, 100_000L, earlier);
        request(creator, 100_000L, later);
        assertThat(getAs(creator.token(), "/api/earnings").json().path("balanceKopecks").asLong()).isZero();
        JsonNode existing = getAs(creator.token(), "/api/earnings/operations/{id}", tail).json();
        assertTiming(existing, "PENDING", later);
        JsonNode rejected = getAs(creator.token(), "/api/earnings/operations/{id}", mixed).json();
        assertTiming(rejected, "REJECTED", earlier);
        assertThat(jdbc.queryForObject(SPLIT, Long.class, mixed, a)).isEqualTo(100_000L);
        assertThat(jdbc.queryForObject(SPLIT, Long.class, mixed, b)).isEqualTo(100_000L);
    }

    private UUID earn(Actor customer, Actor creator, Instant approval) {
        UUID id = submittedApplication(creator, launchCampaign(customer));
        decide(customer, id, "APPROVED", null).andExpect(status().isOk());
        jdbc.update("update application set moderated_at = ? where id = ?", Timestamp.from(approval), id);
        postViews(id, 30_000L, null).andExpect(status().isOk());
        ageSnapshots(id, Duration.ofDays(15));
        earnings.process();
        assertThat(myApplication(creator, id).get("creditedKopecks").asLong()).isEqualTo(300_000L);
        return id;
    }

    private String request(Actor creator, long amount, Instant approval) {
        JsonNode payout = postAs(creator.token(), Map.of("network", "TRC20", "walletAddress", TRON,
                        "amountKopecks", amount, "expectedTransferKopecks", amount - amount / 10 - 550),
                REQUESTS).andExpect(status().isCreated()).json();
        assertTiming(payout, "PENDING", approval);
        return payout.at("/transaction/publicId").asText();
    }

    private static void assertTiming(JsonNode payout, String status, Instant approval) {
        assertThat(payout.at("/transaction/status").asText()).isEqualTo(status);
        assertThat(Instant.parse(payout.at("/transfer/approvedAt").asText())).isEqualTo(approval);
        Instant created = Instant.parse(payout.at("/transaction/createdAt").asText());
        assertThat(Instant.parse(payout.at("/transfer/dueAt").asText())).isEqualTo(created.plus(Duration.ofHours(72)));
    }
}
