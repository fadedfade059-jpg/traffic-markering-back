package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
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
    @Autowired private TransactionTemplate transactions;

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
        JsonNode wallet = wallet(owner);
        assertThat(wallet.required("balanceKopecks").asLong()).isEqualTo(1_500L);
        assertThat(wallet.required("referralEarnedKopecks").asLong()).isEqualTo(1_500L);
        assertThat(wallet.required("earnedKopecks").asLong()).isZero();
        assertThat(wallet.required("payoutReferrals")).isEmpty();
        assertPart(wallet(author).required("payoutReferrals").required(0), id, 300_000L, 0L);
        String offer = jdbc.queryForObject("SELECT public_id FROM campaign WHERE id = ?", String.class, campaign);
        JsonNode offers = getAs(superAdmin(), "/api/admin/analytics/referrals")
                .andExpect(status().isOk()).json().required("offers");
        JsonNode report = java.util.stream.StreamSupport.stream(offers.spliterator(), false)
                .filter(row -> offer.equals(row.path("publicId").asText())).findFirst().orElseThrow().required("money");
        assertThat(report.required("commissionKopecks").asLong()).isEqualTo(30_000L);
        assertThat(report.required("rewardKopecks").asLong()).isEqualTo(1_500L);
        assertThat(report.required("netKopecks").asLong()).isEqualTo(28_500L);
        String payout = send(owner, 1_500L);
        assertPart(wallet(owner).required("payoutReferrals").required(0), payout, 1_500L, 1_500L);
        confirm(owner, payout);
        JsonNode paid = wallet(owner);
        assertThat(paid.required("balanceKopecks").asLong()).isZero();
        assertThat(paid.required("paidOutKopecks").asLong()).isEqualTo(1_500L);
        assertThat(paid.required("referralEarnedKopecks").asLong()).isEqualTo(1_500L);
        assertThat(paid.required("payoutReferrals")).hasSize(1);
        assertPart(paid.required("payoutReferrals").required(0), payout, 1_500L, 1_500L);
        assertThat(summary(root).path("rewards")).isEmpty();
        assertThat(summary(root).path("activeCount").asInt()).isZero();
        assertThat(summary(owner).path("earnedKopecks").asLong()).isEqualTo(1_500L);
    }

    @Test
    void walletShowsOnlyCompleteOwnPayoutsAndDistinguishesZeroFromUnknown() {
        Actor owner = newCreator();
        Actor other = newCreator();
        assertThat(wallet(owner).required("referralEarnedKopecks").asLong()).isZero();
        wallet(other);
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            credit(owner, "EARNING", 3_000L);
            long reward = credit(owner, "REFERRAL_REWARD", 1_000L);
            long foreign = credit(other, "REFERRAL_REWARD", 4_000L);
            request(other, 2_000L);
            String plain = request(owner, 2_000L);
            String cancelled = request(owner, 2_000L);
            postAs(owner.token(), null, "/api/earnings/payouts/{id}/cancel", cancelled).andExpect(status().isOk());
            assertThat(wallet(owner).required("payoutReferrals")).hasSize(1);
            String mixed = request(owner, 2_000L);
            jdbc.update("""
                    insert into payout_trial(public_id, tester_id, network, amount, commission, fee)
                    values ('TRIALPAY', ?, 'TRC20', 2000, 200, 550)
                    """, owner.id());
            JsonNode wallet = wallet(owner);
            assertThat(wallet.required("referralEarnedKopecks").asLong()).isEqualTo(1_000L);
            assertThat(wallet.required("earnedKopecks").asLong()).isEqualTo(3_000L);
            assertThat(wallet.required("reservedKopecks").asLong()).isEqualTo(4_000L);
            assertThat(wallet.required("balanceKopecks").asLong()).isZero();
            JsonNode parts = wallet.required("payoutReferrals");
            assertThat(parts).hasSize(2);
            assertPart(parts.required(0), mixed, 2_000L, 1_000L);
            assertPart(parts.required(1), plain, 2_000L, 0L);

            long payout = jdbc.queryForObject("select id from wallet_transaction where public_id=?", Long.class, mixed);
            jdbc.update("update payout_funding set amount_kopecks=999 where payout_id=? and credit_id=?", payout, reward);
            assertThat(wallet(owner).required("payoutReferrals")).hasSize(1);
            jdbc.update("update payout_funding set amount_kopecks=1000, credit_id=? where payout_id=? and credit_id=?",
                    foreign, payout, reward);
            JsonNode remaining = wallet(owner).required("payoutReferrals");
            assertThat(remaining).hasSize(1);
            assertPart(remaining.required(0), plain, 2_000L, 0L);
            jdbc.update("delete from payout_funding where payout_id=?", payout);
            assertThat(wallet(owner).required("payoutReferrals")).hasSize(1);
        });
    }

    private long credit(Actor owner, String type, long amount) {
        return jdbc.queryForObject("""
                with credited as (
                    update wallet set balance_kopecks=balance_kopecks+? where user_id=? returning id, balance_kopecks
                )
                insert into wallet_transaction(public_id, wallet_id, type, status, amount_kopecks, balance_after_kopecks)
                select ?, id, ?, 'DONE', ?, balance_kopecks from credited returning id
                """, Long.class, amount, owner.id(), UUID.randomUUID().toString().substring(0, 8), type, amount);
    }

    private JsonNode wallet(Actor owner) {
        return getAs(owner.token(), "/api/earnings").andExpect(status().isOk()).json();
    }

    private static void assertPart(JsonNode part, String id, long gross, long referral) {
        assertThat(part).hasSize(3);
        assertThat(part.required("publicId").asText()).isEqualTo(id);
        assertThat(part.required("grossKopecks").asLong()).isEqualTo(gross);
        assertThat(part.required("referralKopecks").asLong()).isEqualTo(referral);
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

    private String request(Actor creator, long gross) {
        return postAs(creator.token(), Map.of("network", "TRC20", "walletAddress", TRON,
                        "amountKopecks", gross, "expectedTransferKopecks", gross - gross / 10 - 550),
                "/api/earnings/payouts").andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
    }

    private String send(Actor creator, long gross) {
        Actor finance = newStaff(Role.FINANCE_MANAGER);
        String id = request(creator, gross);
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
