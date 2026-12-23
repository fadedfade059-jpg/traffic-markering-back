package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.task.EarningsCreditTask;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CampaignHandoffBusinessTest extends CreatorFlowSupport {
    private static final String CARD = "/api/campaigns/{id}";
    private static final String WORKS = CARD + "/applications";
    private static final String OLD = "/api/superadmin/campaigns/{id}/transfer";
    private static final String HANDOFF = OLD + "-with-history";
    private static final long LIMIT = 100_000L;

    @Autowired
    EarningsCreditTask earnings;

    @Test
    void transferKeepsAllWorksCreditsAndUnspentMoneyInTheSameCampaign() {
        Actor owner = fundedCustomer(LIMIT + 500);
        Actor recipient = newCustomer();
        Actor author = newCreator();
        UUID id = launchCampaign(owner, Map.of("budgetKopecks", LIMIT, "ratePerThousandKopecks", 1_000L));
        UUID work = submittedApplication(author, id);
        decide(owner, work, "APPROVED", null).andExpect(status().isOk());
        postViews(work, 30_000, null).andExpect(status().isOk());
        ageApprovedWork(work, Duration.ofDays(8));
        earnings.process();
        postViews(work, 40_000, null).andExpect(status().isOk());
        UUID pending = submittedApplication(newCreator(), id);
        // Ещё 29 одобренных работ и 51 на рассмотрении. Только синтетическая история.
        addHistory(id, newCreator().id());
        JsonNode before = card(owner.token(), id);
        assertThat(before.required("applicationsCount").asInt()).isEqualTo(82);
        assertThat(before.required("spentKopecks").asLong()).isEqualTo(45_954);
        var works = rows("select * from application where campaign_id = ? order by id", id);
        var snapshots = rows("select * from application_view_snapshot where application_id = ? order by id", work);
        var postings = rows("select * from wallet_transaction where campaign_id = ? order by id", id);
        var sources = rows("select * from earning_source where application_id = ? order by credit_id", work);
        assertThat(sources).hasSize(1);
        assertThat(myApplication(author, work).required("creditedKopecks").asLong()).isEqualTo(30_000);
        var body = confirmation(before, recipient);
        JsonNode after = postAs(superAdmin(), body, HANDOFF, id).andExpect(status().isOk()).json();

        assertThat(after.required("customerId").asLong()).isEqualTo(recipient.id());
        for (String field : List.of("id", "publicId", "status", "budgetKopecks", "spentKopecks", "remainingKopecks",
                "applicationsCount", "totalViews", "ratePerThousandKopecks", "viewRegion", "paymentModel")) {
            assertThat(after.required(field)).as(field).isEqualTo(before.required(field));
        }
        assertThat(after.required("transferredBudgetKopecks").asLong()).isEqualTo(LIMIT);
        assertThat(after.required("budgetKopecks").asLong()).isEqualTo(100_000);
        assertThat(after.required("remainingKopecks").asLong()).isEqualTo(54_046);
        assertThat(rows("select * from application where campaign_id = ? order by id", id)).isEqualTo(works);
        assertThat(rows("select * from application_view_snapshot where application_id = ? order by id", work))
                .isEqualTo(snapshots);
        assertThat(rows("select * from wallet_transaction where campaign_id = ? order by id", id)).isEqualTo(postings);
        assertThat(rows("select * from earning_source where application_id = ? order by credit_id", work)).isEqualTo(sources);
        assertThat(wallet(owner).required("balanceKopecks").asLong()).isEqualTo(500);
        JsonNode wallet = wallet(recipient);
        assertThat(wallet.required("balanceKopecks").asLong()).isZero();
        assertThat(wallet.required("allocatedKopecks").asLong()).isEqualTo(LIMIT);
        assertThat(wallet.required("spentKopecks").asLong()).isEqualTo(45_954);
        assertThat(getAs(recipient.token(), WORKS, id).andExpect(status().isOk()).json()).hasSize(82);
        getAs(owner.token(), WORKS, id).andExpect(status().isForbidden());
        decide(owner, pending, "APPROVED", null).andExpect(status().isForbidden());
        postAs(superAdmin(), body, HANDOFF, id).andExpect(status().isConflict());
        assertThat(longColumn("""
                select count(*) from campaign_handoff where campaign_id=? and previous_owner_id=?
                 and recipient_id=? and actor_id=? and budget_kopecks=100000 and spent_kopecks=45954
                 and applications_count=82 and status='ACTIVE'
                """, id, owner.id(), recipient.id(), idOf(superAdmin()))).isOne();

        // После передачи можно модерировать, продолжать зарабатывать и получать только разницу.
        decide(recipient, pending, "APPROVED", null).andExpect(status().isOk());
        postViews(work, 41_000, null).andExpect(status().isOk());
        ageApprovedWork(work, Duration.ofDays(8));
        earnings.process();
        earnings.process();
        assertThat(myApplication(author, work).required("creditedKopecks").asLong()).isEqualTo(41_000);
        assertThat(longColumn("select sum(t.amount_kopecks) from wallet_transaction t join earning_source s "
                + "on s.credit_id=t.id where s.application_id=?", work)).isEqualTo(41_000);
        JsonNode current = card(recipient.token(), id);
        assertThat(current.required("budgetKopecks").asLong()).isEqualTo(LIMIT);
        assertThat(current.required("remainingKopecks").asLong()).isEqualTo(53_046);
        assertThat(wallet(recipient).required("balanceKopecks").asLong()).isZero();
    }

    @Test
    void onlyAdditionalFundsCanBeReleasedEvenAfterAnotherHandoff() {
        Actor owner = fundedCustomer(LIMIT);
        Actor second = fundedCustomer(5_000);
        Actor third = newCustomer();
        UUID id = launchCampaign(owner, Map.of("budgetKopecks", LIMIT));
        patchAs(owner.token(), Map.of("status", "PAUSED"), CARD + "/status", id).andExpect(status().isOk());
        JsonNode preview = card(superAdmin(), id);
        postAs(superAdmin(), confirmation(preview, second), HANDOFF, id).andExpect(status().isOk());
        assertThat(card(second.token(), id).required("status").asText()).isEqualTo("PAUSED");
        assertThat(wallet(second).required("balanceKopecks").asLong()).isEqualTo(5_000L);
        deleteAs(second.token(), CARD, id).andExpect(status().isConflict());
        postAs(superAdmin(), Map.of("userId", third.id()), OLD, id).andExpect(status().isConflict());
        edit(second, id, LIMIT - 1).andExpect(status().isBadRequest());
        edit(second, id, LIMIT + 5_000).andExpect(status().isOk());
        assertThat(wallet(second).required("balanceKopecks").asLong()).isZero();
        edit(second, id, LIMIT + 2_000).andExpect(status().isOk());
        assertThat(wallet(second).required("balanceKopecks").asLong()).isEqualTo(3_000);
        postAs(superAdmin(), confirmation(card(superAdmin(), id), third), HANDOFF, id).andExpect(status().isOk());
        edit(third, id, LIMIT).andExpect(status().isBadRequest());
        edit(third, id, LIMIT + 2_000).andExpect(status().isOk());
        assertThat(wallet(third).required("balanceKopecks").asLong()).isZero();
        assertThat(wallet(owner).required("balanceKopecks").asLong()).isZero();
        assertThat(wallet(second).required("balanceKopecks").asLong()).isEqualTo(3_000);
        assertThat(longColumn("select count(*) from campaign_handoff where campaign_id=?", id)).isEqualTo(2);
    }

    @Test
    void onlySuperAdminCanConfirmTheCurrentStateForAnotherCustomer() {
        Actor owner = fundedCustomer(LIMIT);
        Actor recipient = newCustomer();
        Actor creator = newCreator();
        Actor admin = newStaff(Role.ADMIN);
        UUID id = launchCampaign(owner, Map.of("budgetKopecks", LIMIT));
        JsonNode before = card(superAdmin(), id);
        var body = confirmation(before, recipient);
        postAs(admin.token(), body, HANDOFF, id).andExpect(status().isForbidden());
        postAs(owner.token(), body, HANDOFF, id).andExpect(status().isForbidden());
        for (Actor invalid : List.of(owner, admin, creator)) {
            postAs(superAdmin(), confirmation(before, invalid), HANDOFF, id).andExpect(status().isBadRequest());
        }
        postAs(superAdmin(), Map.of("userId", recipient.id()), HANDOFF, id).andExpect(status().isBadRequest());
        var extra = new HashMap<>(body);
        extra.put("budgetKopecks", 10_000L);
        postAs(superAdmin(), extra, HANDOFF, id).andExpect(status().isBadRequest());
        for (String key : List.of("expectedVersion", "expectedOwnerId", "expectedSpentKopecks", "expectedBudgetKopecks")) {
            var stale = new HashMap<>(body);
            stale.put(key, body.get(key) + 1);
            postAs(superAdmin(), stale, HANDOFF, id).andExpect(status().isConflict());
        }
        takeOffer(creator, id);
        postAs(superAdmin(), body, HANDOFF, id).andExpect(status().isConflict());
        postAs(superAdmin(), Map.of("userId", recipient.id()), OLD, id).andExpect(status().isConflict());
        assertThat(longColumn("select count(*) from campaign_handoff where campaign_id=?", id)).isZero();
        assertThat(card(owner.token(), id).required("customerId").asLong()).isEqualTo(owner.id());
        assertThat(wallet(owner).required("balanceKopecks").asLong()).isZero();
        assertThat(wallet(recipient).required("balanceKopecks").asLong()).isZero();
    }

    @Test
    void transferJournalSurvivesWithdrawalOfLastWorkAtZeroLimit() {
        Actor owner = fundedCustomer(LIMIT);
        Actor recipient = newCustomer();
        Actor creator = newCreator();
        UUID id = launchCampaign(owner, Map.of("budgetKopecks", LIMIT));
        UUID work = takeOffer(creator, id);
        edit(owner, id, 0L).andExpect(status().isOk());
        JsonNode before = card(owner.token(), id);
        assertThat(before.required("handedOff").asBoolean()).isFalse();
        assertThat(before.required("budgetKopecks").asLong()).isZero();
        postAs(superAdmin(), confirmation(before, recipient), HANDOFF, id).andExpect(status().isOk());
        deleteAs(creator.token(), "/api/applications/{id}", work).andExpect(status().isNoContent());
        JsonNode current = card(recipient.token(), id);
        assertThat(current.required("handedOff").asBoolean()).isTrue();
        assertThat(current.required("applicationsCount").asInt()).isZero();
        deleteAs(recipient.token(), CARD, id).andExpect(status().isConflict());
        postAs(superAdmin(), Map.of("userId", owner.id()), OLD, id).andExpect(status().isConflict());
        postAs(superAdmin(), confirmation(current, owner), HANDOFF, id).andExpect(status().isOk());
        assertThat(longColumn("select count(*) from campaign_handoff where campaign_id=?", id)).isEqualTo(2);
        assertThat(wallet(recipient).required("balanceKopecks").asLong()).isZero();
    }

    private void addHistory(UUID campaign, long creator) {
        var batch = new ArrayList<Object[]>();
        for (int i = 0; i < 80; ++i) {
            UUID id = UUID.randomUUID();
            long amount = i < 28 ? 200 : i == 28 ? 354 : 0;
            batch.add(new Object[]{id, id.toString().substring(0, 12), campaign, creator, "https://example.invalid/" + id,
                    "synthetic:" + id, i < 29 ? "APPROVED" : "PENDING", amount, amount});
        }
        jdbc.batchUpdate("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_url, video_key,
                    status, views, accrued_kopecks, credited_kopecks, base_rate_kopecks, created_at)
                values (?, ?, ?, ?, 'YOUTUBE_SHORTS', ?, ?, ?, ?, ?, 0, 1000, now())
                """, batch);
        jdbc.update("update campaign set spent_kopecks=spent_kopecks+5954 where id=?", campaign);
    }

    private List<Map<String, Object>> rows(String sql, UUID id) {
        return jdbc.queryForList(sql, id);
    }

    private Resp edit(Actor owner, UUID id, long budget) {
        var fields = campaignFields();
        fields.put("budgetKopecks", budget);
        fields.put("status", "PAUSED");
        return putAs(owner.token(), fields, CARD, id);
    }

    private JsonNode wallet(Actor owner) {
        return getAs(owner.token(), "/api/wallet").andExpect(status().isOk()).json();
    }

    private JsonNode card(String token, UUID id) {
        return getAs(token, CARD, id).andExpect(status().isOk()).json();
    }

    private static Map<String, Long> confirmation(JsonNode card, Actor recipient) {
        return Map.of("userId", recipient.id(), "expectedOwnerId", card.required("customerId").asLong(),
                "expectedVersion", card.required("version").asLong(),
                "expectedBudgetKopecks", card.required("budgetKopecks").asLong(),
                "expectedSpentKopecks", card.required("spentKopecks").asLong(),
                "expectedApplicationsCount", card.required("applicationsCount").asLong());
    }
}
