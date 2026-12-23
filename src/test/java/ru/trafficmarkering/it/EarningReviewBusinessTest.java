package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EarningReviewBusinessTest extends CreatorFlowSupport {

    private static final String URL = "/api/admin/fraud/applications/{id}/earnings?campaignId={campaignId}";
    private static final String LEGACY = "/api/superadmin/applications/{id}/earnings?campaignId={campaignId}";

    @Test
    void adminPaysOnlyTheMissingAmountAndSuperAdminCannotRepeatIt() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(customer, Map.of("ratePerThousandKopecks", 40L, "maxPaidViews", 600_000L));
        UUID id = legacyVideo(customer, creator, campaign);
        ageApprovedWork(id, Duration.ofDays(8));
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(balance(creator)).isEqualTo(2_000L);
        String admin = newStaff(Role.ADMIN).token();
        JsonNode quote = getAs(admin, URL, id, campaign).andExpect(status().isOk()).json();
        assertThat(quote.path("totalKopecks").asLong()).isEqualTo(7_800L);
        assertThat(quote.path("creditNowKopecks").asLong()).isEqualTo(5_800L);
        assertThat(balance(creator)).isEqualTo(2_000L);
        postAs(admin, ((com.fasterxml.jackson.databind.node.ObjectNode) quote.deepCopy())
                .put("creditNowKopecks", 99_999), URL, id, campaign).andExpect(status().isConflict());
        postAs(admin, quote, URL, id, campaign).andExpect(status().isOk());
        postAs(superAdmin(), quote, URL, id, campaign).andExpect(status().isConflict());
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(balance(creator)).isEqualTo(7_800L);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(7_800L);
        assertThat(longColumn("select count(*) from earning_source where application_id=?", id)).isEqualTo(2L);
    }

    @Test
    void onlyAdminsCanReviewAndTheLegacyRouteRemainsSuperAdminOnly() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(customer, Map.of("ratePerThousandKopecks", 40L, "maxPaidViews", 600_000L));
        UUID id = legacyVideo(customer, creator, campaign);
        JsonNode quote = getAs(superAdmin(), LEGACY, id, campaign).andExpect(status().isOk()).json();
        String admin = newStaff(Role.ADMIN).token();
        getAs(admin, LEGACY, id, campaign).andExpect(status().isForbidden());
        postAs(admin, quote, LEGACY, id, campaign).andExpect(status().isForbidden());
        for (Actor actor : java.util.List.of(creator, customer, newStaff(Role.FINANCE_MANAGER))) {
            getAs(actor.token(), URL, id, campaign).andExpect(status().isForbidden());
            postAs(actor.token(), quote, URL, id, campaign).andExpect(status().isForbidden());
        }
        assertThat(longColumn("select accrued_kopecks from application where id=?", id)).isEqualTo(2_000L);
        postAs(superAdmin(), quote, LEGACY, id, campaign).andExpect(status().isOk());
    }

    @Test
    void adminCannotReviewOwnWorkEvenWithAnotherAdminsQuote() {
        Actor customer = fundedCustomer(FUNDS);
        Actor author = newStaff(Role.ADMIN);
        UUID campaign = launchCampaign(customer, Map.of("ratePerThousandKopecks", 40L, "maxPaidViews", 600_000L));
        UUID id = legacyVideo(customer, author, campaign);
        JsonNode quote = getAs(superAdmin(), URL, id, campaign).andExpect(status().isOk()).json();
        getAs(author.token(), URL, id, campaign).andExpect(status().isForbidden());
        postAs(author.token(), quote, URL, id, campaign).andExpect(status().isForbidden());
        assertThat(longColumn("select accrued_kopecks from application where id=?", id)).isEqualTo(2_000L);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000L);
    }

    @Test
    void snapshotUsesOriginalEvidenceAndKeepsTheHold() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(customer, Map.of("ratePerThousandKopecks", 40L, "maxPaidViews", 600_000L));
        UUID id = legacyVideo(customer, creator, campaign);
        jdbc.update("update application set submitted_at=now(), billing_views=50000, base_rate_kopecks=40, "
                + "billing_snapshot_id=(select id from application_view_snapshot where application_id=?) "
                + "where id=?", id, id);
        // Уровень мог измениться между подачей и перерасчётом.
        patchAs(newStaff(Role.ADMIN).token(), Map.of("trustLevel", "TRUSTED", "note", "Проверен"),
                "/api/admin/fraud/creators/{id}/trust", creator.id()).andExpect(status().isOk());
        JsonNode quote = getAs(superAdmin(), URL, id, campaign).andExpect(status().isOk()).json();
        assertThat(quote.path("calculatedViews").asLong()).isEqualTo(195_000L);
        assertThat(quote.path("creditNowKopecks").asLong()).isZero();
        assertThat(longColumn("select billing_views from application where id=?", id)).isEqualTo(50_000L);
        postAs(superAdmin(), quote, URL, id, campaign).andExpect(status().isOk());
        assertThat(longColumn("select billing_views from application where id=?", id)).isEqualTo(195_000L);
        assertThat(balance(creator)).isZero();
        ageApprovedWork(id, Duration.ofDays(8));
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(balance(creator)).isEqualTo(7_800L);
    }

    @Test
    void laterReservationsCannotBeSpentOnAnEarlierVideo() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(customer, Map.of("ratePerThousandKopecks", 40L, "maxPaidViews", 600_000L));
        UUID first = legacyVideo(customer, creator, campaign);
        JsonNode quote = getAs(superAdmin(), URL, first, campaign).andExpect(status().isOk()).json();
        Actor other = newCreator();
        connectAccount(other, "YOUTUBE_SHORTS", 3_000L);
        UUID second = submittedApplication(other, campaign);
        decide(customer, second, "APPROVED", null).andExpect(status().isOk());
        postViews(second, 137_500L, null).andExpect(status().isOk());
        // Состояние до отмены потолка. Из 100 долларов 20 заняты первым автором и 55 вторым.
        jdbc.update("update application set accrued_kopecks=2000 where id=?", first);
        jdbc.update("update campaign set budget_kopecks=10000, spent_kopecks=7500 where id=?", campaign);
        getAs(superAdmin(), URL, first, campaign).andExpect(status().isConflict());
        postAs(superAdmin(), quote, URL, first, campaign).andExpect(status().isConflict());
        assertThat(longColumn("select accrued_kopecks from application where id=?", second)).isEqualTo(5_500L);
        assertThat(longColumn("select accrued_kopecks from application where id=?", first)).isEqualTo(2_000L);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(7_500L);
    }

    private UUID legacyVideo(Actor customer, Actor creator, UUID campaign) {
        connectAccount(creator, "YOUTUBE_SHORTS", 3_000L);
        UUID id = submittedApplication(creator, campaign);
        decide(customer, id, "APPROVED", null).andExpect(status().isOk());
        postViews(id, 195_008L, null).andExpect(status().isOk());
        assertThat(myApplication(creator, id).path("accruedKopecks").asLong()).isEqualTo(7_800L);
        jdbc.update("update application set accrued_kopecks=2000 where id=?", id);
        jdbc.update("update campaign set spent_kopecks=2000 where id=?", campaign);
        return id;
    }

    private long balance(Actor creator) {
        return getAs(creator.token(), "/api/earnings").json().path("balanceKopecks").asLong();
    }
}
