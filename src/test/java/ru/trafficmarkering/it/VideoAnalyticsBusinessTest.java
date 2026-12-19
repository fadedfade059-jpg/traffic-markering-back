package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.VideoMetrics;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.admin.VideoAnalyticsService;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class VideoAnalyticsBusinessTest extends CreatorFlowSupport {

    private static final String URL = "/api/admin/analytics/videos";
    private static final String WEEK = URL + "?days=7&step=DAY&tz=Europe/Moscow";

    @Autowired private VideoAnalyticsService analytics;

    @Test
    void administratorsHaveVideoStatsButOnlySuperAdminsHavePlatformFinance() {
        String admin = staff(Role.ADMIN);
        getAs(admin, WEEK).andExpect(status().isOk());
        getAs(admin, "/api/superadmin/dashboard").andExpect(status().isForbidden());
        getAs(superAdmin(), URL + "?step=MONTH").andExpect(status().isOk());
        getAs(creator(), WEEK).andExpect(status().isForbidden());
        getAs(customer(), WEEK).andExpect(status().isForbidden());
        getAs(staff(Role.FINANCE_MANAGER), WEEK).andExpect(status().isForbidden());
        getAs(null, WEEK).andExpect(status().isUnauthorized());
        getAs(admin, URL + "?days=0").andExpect(status().isBadRequest());
        getAs(admin, URL + "?days=366").andExpect(status().isBadRequest());
        getAs(admin, URL + "?tz=Invalid/Place").andExpect(status().isBadRequest());
        getAs(admin, URL + "?step=YEAR").andExpect(status().isBadRequest());
    }

    @Test
    void onlyActiveLinksFromCurrentIntegrationAndDistinctOwnersAreCounted() {
        String admin = staff(Role.ADMIN);
        JsonNode before = getAs(admin, WEEK).andExpect(status().isOk()).json();
        Actor author = newCreator();
        connectAccount(author, "TIKTOK", 1L);
        connectAccount(author, "YOUTUBE_SHORTS", 2L);
        connectAccount(author, "INSTAGRAM", 3L);
        jdbc.update("update social_account set connected_at = ? where user_id = ? and platform = 'YOUTUBE_SHORTS'",
                ago(Duration.ofDays(30)), author.id());
        jdbc.update("update social_account set link_method = 'SCRAPE' where user_id = ? and platform = 'INSTAGRAM'",
                author.id());
        connectAccount(author, "INSTAGRAM", 4L);
        jdbc.update("update social_account set status = 'REVOKED' where user_id = ? and followers = 4", author.id());
        connectAccount(author, "INSTAGRAM", 5L);
        jdbc.update("update social_account set status = 'EXPIRED' where user_id = ? and followers = 5", author.id());

        JsonNode after = getAs(admin, WEEK).andExpect(status().isOk()).json();
        assertThat(delta(before, after, "activeAccounts")).isEqualTo(2);
        assertThat(delta(before, after, "newAccounts")).isEqualTo(1);
        assertThat(delta(before, after, "activeOwners")).isEqualTo(1);
        for (String platform : new String[]{"TIKTOK", "INSTAGRAM", "YOUTUBE_SHORTS"}) {
            JsonNode old = row(before, "platforms", "platform", platform);
            JsonNode current = row(after, "platforms", "platform", platform);
            assertThat(delta(old, current, "activeAccounts")).isEqualTo(platform.equals("INSTAGRAM") ? 0 : 1);
            assertThat(delta(old, current, "newAccounts")).isEqualTo(platform.equals("TIKTOK") ? 1 : 0);
        }
        assertThat(after.toString()).doesNotContain(author.email(), "access_token", "externalId");
    }

    @Test
    void submissionsAreNotOfferReservationsOrQuotesAndReducedIsASubsetOfApproved() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaign = launchCampaign(customer);
        UUID empty = launchCampaign(customer);
        Actor author = newCreator();
        Actor other = newCreator();
        String admin = staff(Role.ADMIN);
        JsonNode before = getAs(admin, WEEK).andExpect(status().isOk()).json().required("total");

        UUID approved = submittedApplication(author, campaign);
        jdbc.update("""
                update application set status = 'APPROVED', views = 1000, accrued_kopecks = 100,
                created_at = ?, submitted_at = now() where id = ?
                """, ago(Duration.ofDays(20)), approved);
        UUID reduced = submittedApplication(author, campaign);
        jdbc.update("""
                update application set status = 'COMPLETED', views = 1200, accrued_kopecks = 60,
                payout_reduction_percent = 50, payout_reduction_reason = 'Нарушена длительность' where id = ?
                """, reduced);
        UUID rejected = submittedApplication(other, campaign);
        jdbc.update("update application set status = 'REJECTED', views = 800 where id = ?", rejected);
        UUID pending = submittedApplication(other, campaign);
        jdbc.update("update application set views = 50 where id = ?", pending);
        UUID prior = submittedApplication(author, campaign);
        jdbc.update("update application set views = 400, submitted_at = ? where id = ?",
                ago(Duration.ofDays(9)), prior);
        putVideo(takeOffer(author, campaign), "IN_PROGRESS");
        takeOffer(other, empty);

        JsonNode report = getAs(admin, WEEK).andExpect(status().isOk()).json();
        assertThat(delta(before, report.required("total"), "submitted")).isEqualTo(4);
        assertThat(delta(before, report.required("total"), "creators")).isEqualTo(2);
        VideoMetrics metrics = new VideoMetrics(4, 2, 1, 2, 1, 1, 3050, 2200, 160);
        assertThat(campaignMetrics(report, campaign)).isEqualTo(metrics);
        assertThat(campaignMetrics(report, empty)).isEqualTo(VideoMetrics.ZERO);
        long seriesCount = 0;
        for (JsonNode point : report.required("points")) {
            seriesCount += point.required("metrics").required("submitted").asLong();
        }
        assertThat(seriesCount).isEqualTo(report.required("total").required("submitted").asLong());
        JsonNode all = getAs(admin, URL + "?step=MONTH").andExpect(status().isOk()).json();
        assertThat(campaignMetrics(all, campaign).submitted()).isEqualTo(5);
        assertThat(campaignMetrics(all, campaign).views()).isEqualTo(3450);
    }

    @Test
    void dailyDigestAndDashboardUseTheSameHalfOpenLocalDates() {
        ZoneId zone = ZoneId.of("Europe/Moscow");
        LocalDate day = LocalDate.now(zone).minusDays(3);
        Instant start = day.atStartOfDay(zone).toInstant();
        Instant end = day.plusDays(1).atStartOfDay(zone).toInstant();
        UUID campaign = launchCampaign(fundedCustomer(FUNDS));
        Actor author = newCreator();
        for (Instant time : new Instant[]{start.minusSeconds(1), start, end.minusSeconds(1), end}) {
            UUID id = submittedApplication(author, campaign);
            jdbc.update("update application set submitted_at = ? where id = ?", Timestamp.from(time), id);
        }
        VideoAnalyticsDTO report = analytics.summary(start, end, zone);
        assertThat(report.points()).hasSize(1);
        assertThat(report.points().get(0).metrics()).isEqualTo(report.total());
        assertThat(report.campaigns()).filteredOn(row -> row.campaignId().equals(campaign)).singleElement()
                .satisfies(row -> assertThat(row.metrics().submitted()).isEqualTo(2));
    }

    @Test
    void localMidnightSplitsVolumesButNotDistinctAuthorsAndNeverDiscountsAccruedAmountsTwice() {
        ZoneId zone = ZoneId.of("Europe/Moscow");
        LocalDate day = LocalDate.now(zone).minusDays(22);
        Instant start = day.atStartOfDay(zone).toInstant();
        Instant midnight = day.plusDays(1).atStartOfDay(zone).toInstant();
        Instant end = day.plusDays(2).atStartOfDay(zone).toInstant();
        VideoAnalyticsDTO before = analytics.summary(start, end, zone);
        UUID campaign = launchCampaign(fundedCustomer(FUNDS));
        Actor author = newCreator();
        UUID first = submittedApplication(author, campaign);
        UUID second = submittedApplication(author, campaign);
        jdbc.update("""
                update application set status = 'APPROVED', submitted_at = ?, views = 1700000000,
                    accrued_kopecks = 701 where id = ?
                """, Timestamp.from(midnight.minusNanos(1000)), first);
        jdbc.update("""
                update application set status = 'COMPLETED', submitted_at = ?, views = 1500000000,
                    payout_reduction_percent = 50, payout_reduction_reason = 'Частичное выполнение',
                    accrued_kopecks = 302 where id = ?
                """, Timestamp.from(midnight), second);

        VideoAnalyticsDTO after = analytics.summary(start, end, zone);
        assertThat(after.points()).hasSize(2);
        assertThat(after.points().get(0).metrics().views() - before.points().get(0).metrics().views())
                .isEqualTo(1_700_000_000L);
        assertThat(after.points().get(1).metrics().views() - before.points().get(1).metrics().views())
                .isEqualTo(1_500_000_000L);
        assertThat(after.total().creators() - before.total().creators()).isOne();
        assertThat(after.total().accruedKopecks() - before.total().accruedKopecks()).isEqualTo(1003L);
        assertThat(after.campaigns()).filteredOn(row -> row.campaignId().equals(campaign)).singleElement()
                .satisfies(row -> assertThat(row.metrics()).isEqualTo(
                        new VideoMetrics(2, 1, 0, 2, 1, 0, 3_200_000_000L, 3_200_000_000L, 1003L)));
    }

    private VideoMetrics campaignMetrics(JsonNode report, UUID id) {
        return json.convertValue(row(report, "campaigns", "campaignId", id.toString()).required("metrics"),
                VideoMetrics.class);
    }

    private static long delta(JsonNode before, JsonNode after, String key) {
        return after.required(key).asLong() - before.required(key).asLong();
    }

    private static JsonNode row(JsonNode report, String collection, String key, String value) {
        for (JsonNode row : report.required(collection)) {
            if (value.equals(row.required(key).asText())) {
                return row;
            }
        }
        throw new AssertionError("Нет строки " + collection + " для " + value);
    }
}
