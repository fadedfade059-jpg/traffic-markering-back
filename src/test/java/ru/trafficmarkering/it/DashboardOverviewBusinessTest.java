package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.dto.admin.DashboardOverviewDTO.Period;
import ru.trafficmarkering.dto.admin.DashboardOverviewDTO.Queue;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.DashboardOverviewRepository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DashboardOverviewBusinessTest extends CreatorFlowSupport {
    private static final String API = "/api/superadmin/dashboard/overview";

    @Autowired private DashboardOverviewRepository repository;

    @Test
    void readinessRespondsWithoutAdminCredentialsWhenAppIsReady() {
        getAs(null, "/api/public/ready").andExpect(status().isOk());
    }

    @Test
    void onlyCurrentSuperAdminsCanSeeTheOverviewAndAllTimeHasNoComparison() {
        getAs(null, API).andExpect(status().isUnauthorized());
        for (String token : new String[]{staff(Role.ADMIN), staff(Role.FINANCE_MANAGER), creator(), customer()}) {
            getAs(token, API).andExpect(status().isForbidden());
        }
        Actor staff = newStaff(Role.SUPER_ADMIN);
        getAs(staff.token(), API).andExpect(status().isOk());
        jdbc.update("update users set role = 'ADMIN' where id = ?", staff.id());
        getAs(staff.token(), API).andExpect(status().isForbidden());

        String boss = superAdmin();
        getAs(boss, API + "?days=0").andExpect(status().isBadRequest());
        getAs(boss, API + "?days=366").andExpect(status().isBadRequest());
        JsonNode all = getAs(boss, API).andExpect(status().isOk()).json();
        assertThat(all.required("from").isNull()).isTrue();
        assertThat(all.required("previousFrom").isNull()).isTrue();
        assertThat(all.required("previous").isNull()).isTrue();
        assertThat(all.required("current").required("returningAuthors").isNull()).isTrue();
        assertThat(all.toString()).doesNotContain("userId", "creatorId", "customerId", "email", "videoUrl");

        JsonNode week = getAs(boss, API + "?days=7").andExpect(status().isOk()).json();
        Instant to = Instant.parse(week.required("to").asText());
        Instant from = Instant.parse(week.required("from").asText());
        assertThat(Duration.between(from, to)).isEqualTo(Duration.ofDays(7));
        assertThat(Duration.between(Instant.parse(week.required("previousFrom").asText()), from))
                .isEqualTo(Duration.ofDays(7));
        assertThat(week.required("previous").has("returningAuthors")).isTrue();
    }

    @Test
    void submissionDatesSplitAuthorsAndDoNotDuplicateReturningAuthorsOrAmounts() {
        Instant start = Instant.parse("2006-04-04T12:00:00Z");
        Instant end = start.plus(Duration.ofDays(7));
        UUID campaign = launchCampaign(fundedCustomer(FUNDS));
        Actor returning = newCreator();
        Actor first = newCreator();
        video(returning, campaign, start.minusSeconds(2), "APPROVED", 50, 10, 0);
        video(returning, campaign, start.minusSeconds(1), "REJECTED", 25, 0, 0);
        video(returning, campaign, start, "APPROVED", 1_800_000_000L, 400, 40);
        video(returning, campaign, start.plusSeconds(5), "COMPLETED", 1_500_000_000L, 600, 600);
        video(first, campaign, start.plusSeconds(10), "REJECTED", 15, 0, 0);
        UUID old = video(first, campaign, end.minusSeconds(1), "PENDING", 80, 0, 0);
        jdbc.update("update application set created_at = submitted_at, submitted_at = null where id = ?", old);
        video(first, campaign, end, "APPROVED", 999, 300, 0);
        UUID quote = takeOffer(first, campaign);
        putVideo(quote, "IN_PROGRESS");
        jdbc.update("update application set created_at = ? where id = ?", Timestamp.from(start.minusSeconds(1)), quote);

        assertThat(repository.period(start, end)).isEqualTo(new Period(0, 0, 2, 1L,
                4, 2, 1, 1, 3_300_000_095L, 3_300_000_000L, 1000, 0, 0, 0, 0, 0));
        assertThat(repository.period(start.minus(Duration.ofDays(7)), start)).isEqualTo(new Period(0, 0, 1, 0L,
                2, 1, 0, 1, 75, 50, 10, 0, 0, 0, 0, 0));
    }

    @Test
    void queueDistinguishesUnmeasuredAndZeroAndCountsOnlyPositiveOutstandingBalances() {
        Instant to = Instant.parse("2004-01-30T12:00:00Z");
        UUID campaign = launchCampaign(fundedCustomer(FUNDS));
        Actor author = newCreator();
        assertThat(repository.queue(to)).isEqualTo(new Queue(0, 0, 0, null, 0, 0, 0));
        video(author, campaign, to.minus(Duration.ofHours(73)), "PENDING", 0, 0, 0);
        UUID zero = video(author, campaign, to.minus(Duration.ofHours(72)), "PENDING", 0, 0, 0);
        jdbc.update("update application set views_synced_at = submitted_at where id = ?", zero);
        UUID snapshot = video(author, campaign, to.minus(Duration.ofHours(24)), "PENDING", 0, 0, 0);
        jdbc.update("update application set billing_views = 0 where id = ?", snapshot);
        video(author, campaign, to.minusSeconds(200), "APPROVED", 100, 500, 300);
        video(author, campaign, to.minusSeconds(180), "COMPLETED", 120, 400, 0);
        video(author, campaign, to.minusSeconds(150), "APPROVED", 110, 30, 60);
        video(author, campaign, to.minusSeconds(120), "REJECTED", 5, 600, 0);
        video(author, campaign, to, "PENDING", 0, 0, 0);
        assertThat(repository.queue(to)).isEqualTo(new Queue(3, 2, 1, 73L, 1, 2, 600));
    }

    @Test
    void campaignFundsCountEachOwnerOnceAndClampRemainingPerCampaign() {
        Actor owner = fundedCustomer(FUNDS);
        Actor author = newCreator();
        JsonNode before = overview();
        UUID low = launchCampaign(owner);
        UUID overspent = launchCampaign(owner);
        UUID fresh = launchCampaign(owner);
        UUID paused = launchCampaign(owner);
        UUID done = launchCampaign(owner);
        postAs(owner.token(), null, "/api/campaigns/drafts").andExpect(status().isOk());
        submittedApplication(author, low);
        submittedApplication(author, low);
        putVideo(takeOffer(author, overspent), "IN_PROGRESS");
        jdbc.update("update campaign set created_at = ?, spent_kopecks = ?, handed_off = true where id = ?",
                ago(Duration.ofDays(10)), BUDGET * 9 / 10, low);
        jdbc.update("update campaign set created_at = ?, spent_kopecks = ? where id = ?",
                ago(Duration.ofDays(9)), BUDGET + 10, overspent);
        jdbc.update("update campaign set spent_kopecks = ? where id = ?", BUDGET * 9 / 10 - 1, fresh);
        jdbc.update("update campaign set status = 'PAUSED' where id = ?", paused);
        jdbc.update("update campaign set status = 'COMPLETED' where id = ?", done);
        JsonNode after = overview();
        assertThat(delta(before, after, "/current/newCampaigns")).isEqualTo(5);
        assertThat(delta(before, after, "/funds/active")).isEqualTo(3);
        assertThat(delta(before, after, "/funds/activeCustomers")).isOne();
        assertThat(delta(before, after, "/funds/paused")).isOne();
        assertThat(delta(before, after, "/funds/completed")).isOne();
        assertThat(delta(before, after, "/funds/lowBudget")).isEqualTo(2);
        assertThat(delta(before, after, "/funds/idle")).isOne();
        assertThat(delta(before, after, "/funds/handedOff")).isOne();
        assertThat(delta(before, after, "/funds/activeBudgetKopecks")).isEqualTo(3 * BUDGET);
        assertThat(delta(before, after, "/funds/activeSpentKopecks")).isEqualTo(28 * BUDGET / 10 + 9);
        assertThat(delta(before, after, "/funds/activeRemainingKopecks")).isEqualTo(2 * BUDGET / 10 + 1);
    }

    @Test
    void confirmedTransfersRewardsAndCreatorCreditsUseTheirOwnDatesAndStatuses() {
        String finance = staff(Role.FINANCE_MANAGER);
        String code = postAs(customer(), null, "/api/partner").andExpect(status().isOk()).json().required("code").asText();
        JsonNode before = overview();
        long allEarnings = getAs(superAdmin(), API).json().at("/current/earningKopecks").asLong();
        String customer = register(uniqueEmail("overview"), "Заказчик", Role.CUSTOMER, code);
        Actor creator = newCreator();
        String id = postAs(customer, Map.of("amountKopecks", 100_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", id).andExpect(status().isOk());
        postAs(customer, Map.of("amountKopecks", 150_000L), "/api/wallet/top-ups").andExpect(status().isCreated());
        fundedCustomer(50_000L);
        jdbc.update("insert into wallet(user_id) values (?) on conflict (user_id) do nothing", creator.id());
        for (String state : new String[]{"DONE", "REJECTED", "CANCELLED"}) {
            jdbc.update("""
                    insert into wallet_transaction(public_id, wallet_id, type, status, amount_kopecks, balance_after_kopecks)
                    select ?, id, 'EARNING', ?, 125, 125 from wallet where user_id = ?
                    """, UUID.randomUUID().toString().substring(0, 12), state, creator.id());
        }
        JsonNode after = overview();
        assertThat(delta(before, after, "/current/customers")).isEqualTo(2);
        assertThat(delta(before, after, "/current/creators")).isOne();
        assertThat(delta(before, after, "/current/topUpsKopecks")).isEqualTo(150_000L);
        assertThat(delta(before, after, "/current/commissionKopecks")).isEqualTo(10_000L);
        assertThat(delta(before, after, "/current/partnerRewardsKopecks")).isEqualTo(500L);
        assertThat(delta(before, after, "/current/earningKopecks")).isEqualTo(125L);
        assertThat(getAs(superAdmin(), API).json().at("/current/earningKopecks").asLong() - allEarnings).isEqualTo(125L);
    }

    private UUID video(Actor author, UUID campaign, Instant at, String status, long views, long accrued, long credited) {
        UUID id = submittedApplication(author, campaign);
        jdbc.update("""
                update application set submitted_at = ?, status = ?, views = ?, accrued_kopecks = ?, credited_kopecks = ?
                where id = ?
                """, Timestamp.from(at), status, views, accrued, credited, id);
        return id;
    }

    private JsonNode overview() {
        return getAs(superAdmin(), API + "?days=30").andExpect(status().isOk()).json();
    }

    private long delta(JsonNode before, JsonNode after, String path) {
        return after.requiredAt(path).asLong() - before.requiredAt(path).asLong();
    }
}
