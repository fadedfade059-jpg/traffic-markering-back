package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CampaignHandoffConcurrencyBusinessTest extends CustomerMoneySupport {

    @Test
    void onlyOneRecipientCanReceiveTheSameFundedCampaign() throws Exception {
        String boss = superAdmin();
        long limit = 1_000_00L;
        String owner = fundedCustomer(limit + 15_00L);
        String first = customer();
        String second = customer();
        long ownerId = meId(owner);
        long firstId = meId(first);
        long secondId = meId(second);
        UUID id = UUID.fromString(activeCampaign(owner, "Один резерв", limit).get("id").asText());
        JsonNode before = getAs(boss, "/api/campaigns/{id}", id).andExpect(status().isOk()).json();
        assertThat(before.get("customerId").asLong()).isEqualTo(ownerId);
        assertThat(balance(owner)).isEqualTo(15_00L);
        assertThat(balance(first)).isZero();
        assertThat(balance(second)).isZero();
        var postings = transactionIds(ownerId, firstId, secondId);

        // Оба подтверждения сформированы по одному и тому же состоянию кампании.
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        int firstStatus;
        int secondStatus;
        try {
            var one = pool.submit(() -> transfer(start, boss, id, firstId, before));
            var two = pool.submit(() -> transfer(start, boss, id, secondId, before));
            firstStatus = one.get(30, TimeUnit.SECONDS);
            secondStatus = two.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(List.of(firstStatus, secondStatus)).containsExactlyInAnyOrder(200, 409);
        String winner = firstStatus == 200 ? first : second;
        JsonNode after = getAs(winner, "/api/campaigns/{id}", id).andExpect(status().isOk()).json();
        assertThat(after.get("customerId").asLong()).isEqualTo(firstStatus == 200 ? firstId : secondId);
        assertThat(after.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(after.get("budgetKopecks").asLong()).isEqualTo(limit);
        assertThat(after.get("spentKopecks").asLong()).isZero();
        assertThat(after.get("remainingKopecks").asLong()).isEqualTo(limit);
        assertThat(balance(owner)).isEqualTo(15_00L);
        assertThat(balance(first)).isZero();
        assertThat(balance(second)).isZero();
        assertThat(transactionIds(ownerId, firstId, secondId)).isEqualTo(postings);
        assertThat(jdbc.queryForObject("select count(*) from campaign_handoff where campaign_id = ?",
                Long.class, id)).isEqualTo(1L);
    }

    private int transfer(CyclicBarrier start, String boss, UUID id, long recipientId, JsonNode before)
            throws Exception {
        var body = Map.of(
                "userId", recipientId,
                "expectedOwnerId", before.get("customerId").asLong(),
                "expectedBudgetKopecks", before.get("budgetKopecks").asLong(),
                "expectedSpentKopecks", before.get("spentKopecks").asLong(),
                "expectedApplicationsCount", before.get("applicationsCount").asLong(),
                "expectedVersion", before.get("version").asLong());
        start.await(10, TimeUnit.SECONDS);
        return postAs(boss, body, "/api/superadmin/campaigns/{id}/transfer-with-history", id).status();
    }

    private List<Long> transactionIds(long owner, long first, long second) {
        return jdbc.queryForList("""
                select t.id from wallet_transaction t join wallet w on w.id = t.wallet_id
                where w.user_id in (?, ?, ?) order by t.id
                """, Long.class, owner, first, second);
    }
}
