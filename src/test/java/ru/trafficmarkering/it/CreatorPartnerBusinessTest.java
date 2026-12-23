package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.task.EarningsCreditTask;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CreatorPartnerBusinessTest extends CreatorFlowSupport {

    @Autowired private EarningsCreditTask earnings;

    @Test
    void videoActivatesBeforeHoldButOnlyConfirmedPayoutPaysAndBonusNeverPaysAgain() {
        Actor brand = fundedCustomer(FUNDS);
        Actor root = newCustomer();
        Actor owner = invitedCreator(activate(root));
        Actor author = invitedCreator(activate(owner));
        UUID campaign = launchCampaign(brand);
        UUID app = submittedApplication(author, campaign);
        decide(brand, app, "APPROVED", null).andExpect(status().isOk());
        assertThat(summary(owner).path("activeCount").asInt()).isZero();
        postViews(app, 30_000L, null).andExpect(status().isOk());
        assertThat(summary(owner).path("activeCount").asInt()).isOne();
        assertThat(summary(owner).path("earnedKopecks").asLong()).isZero();
        for (String flag : List.of("SUSPICIOUS", "FRAUD", "VERIFIED")) {
            jdbc.update("update application set fraud_status=? where id=?", flag, app);
            assertThat(summary(owner).path("activeCount").asInt()).isEqualTo(flag.equals("VERIFIED") ? 1 : 0);
        }
        ageApprovedWork(app, Duration.ofDays(8));
        earnings.process();
        String id = send(author, 300_000L);
        assertThat(summary(owner).path("earnedKopecks").asLong()).isZero();
        confirm(author, id);
        postAs(author.token(), null, "/api/earnings/payouts/{id}/confirm", id).andExpect(status().isConflict());
        JsonNode profile = summary(owner);
        assertThat(profile.path("rewards")).hasSize(1);
        assertThat(profile.at("/rewards/0/commissionKopecks").asLong()).isEqualTo(30_000L);
        assertThat(profile.at("/rewards/0/rateBps").asInt()).isEqualTo(500);
        assertThat(profile.path("earnedKopecks").asLong()).isEqualTo(1_500L);
        assertThat(getAs(owner.token(), "/api/earnings").json().path("balanceKopecks").asLong()).isEqualTo(1_500L);
        String offer = jdbc.queryForObject("SELECT public_id FROM campaign WHERE id = ?", String.class, campaign);
        JsonNode offers = getAs(superAdmin(), "/api/admin/analytics/referrals")
                .andExpect(status().isOk()).json().required("offers");
        JsonNode report = java.util.stream.StreamSupport.stream(offers.spliterator(), false)
                .filter(row -> offer.equals(row.path("publicId").asText())).findFirst().orElseThrow().required("money");
        assertThat(report.required("commissionKopecks").asLong()).isEqualTo(30_000L);
        assertThat(report.required("rewardKopecks").asLong()).isEqualTo(1_500L);
        assertThat(report.required("netKopecks").asLong()).isEqualTo(28_500L);
        confirm(owner, send(owner, 1_500L));
        assertThat(summary(root).path("rewards")).isEmpty();
        assertThat(summary(root).path("activeCount").asInt()).isZero();
        assertThat(summary(owner).path("earnedKopecks").asLong()).isEqualTo(1_500L);
    }

    private Actor invitedCreator(String code) {
        String email = uniqueEmail("partner-author");
        String token = register(email, "Креатор", Role.CREATOR, code);
        return new Actor(token, idOf(token), email);
    }

    private String activate(Actor actor) {
        return postAs(actor.token(), null, "/api/partner").andExpect(status().isOk()).json().required("code").asText();
    }

    private JsonNode summary(Actor owner) {
        return getAs(owner.token(), "/api/partner").andExpect(status().isOk()).json();
    }

    private String send(Actor creator, long gross) {
        Actor finance = newStaff(Role.FINANCE_MANAGER);
        String id = postAs(creator.token(), Map.of("network", "TRC20", "walletAddress", TRON,
                        "amountKopecks", gross, "expectedTransferKopecks", gross - gross / 10 - 550),
                "/api/earnings/payouts").andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        String claimed = postAs(finance.token(), null, "/api/finance/payouts/{id}/claim", id)
                .andExpect(status().isOk()).json().at("/transfer/claimedAt").asText();
        postAs(finance.token(), Map.of("txId", "tron-" + id, "proofKeys", List.of("transfer-proofs/receipt.png"),
                "claimedAt", claimed), "/api/finance/payouts/{id}/sent", id).andExpect(status().isOk());
        return id;
    }

    private void confirm(Actor creator, String id) {
        postAs(creator.token(), null, "/api/earnings/payouts/{id}/confirm", id).andExpect(status().isOk());
    }
}
