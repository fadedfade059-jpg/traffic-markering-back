package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.dto.admin.TrafficLinkDTO;
import ru.trafficmarkering.dto.admin.TrafficLinkDTO.TrafficFunnel;
import ru.trafficmarkering.service.auth.SourceAnalytics;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrafficFunnelBusinessTest extends CreatorFlowSupport {

    private static final String LINKS = "/api/admin/traffic-links";
    private static final String CONSENT = "/api/profile/source-analytics";

    @Autowired private SourceAnalytics analytics;

    @Test
    void attributesActivityOnBothSidesWithoutMultiplyingPeopleOrViews() {
        String source = create();
        String other = create();
        Actor author = newCreator();
        Actor reserved = newCreator();
        Actor advertiser = fundedCustomer(FUNDS);
        Actor external = newCreator();
        track(source, author, 0);
        track(source, reserved, 0);
        track(source, advertiser, 0);
        track(other, external, 0);
        click(source); // без регистрации
        connectAccount(author, "TIKTOK", 1L);
        connectAccount(author, "YOUTUBE_SHORTS", 2L);
        connectAccount(reserved, "INSTAGRAM", 3L);
        jdbc.update("update social_account set status='REVOKED' where user_id=?", reserved.id());
        UUID campaign = launchCampaign(advertiser);
        launchCampaign(advertiser, Map.of("status", "DRAFT"));
        takeOffer(reserved, campaign);
        video(author, campaign, "APPROVED", 100);
        video(author, campaign, "COMPLETED", 200);
        video(author, campaign, "REJECTED", 30);
        video(external, campaign, "PENDING", 500);
        video(external, campaign, "IN_PROGRESS", 900);
        video(author, launchCampaign(fundedCustomer(FUNDS)), "PENDING", 5);

        JsonNode report = row(source, "?days=7");
        assertThat(report.required("periodVisits").asInt()).isEqualTo(4);
        assertThat(report.toString()).doesNotContain(author.email(), advertiser.email(), "userId", "eventId");
        assertThat(funnel(report)).isEqualTo(new TrafficFunnel(
                2, 1, 0, 0, 0, 0, 1, 2, 1, 1, 4, 2, 335, 1, 1, 2, 1, 4, 830, 0, 0, 0, 0));
        assertThat(funnel(row(other, ""))).isEqualTo(new TrafficFunnel(
                1, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1, 0, 500, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
    }

    @Test
    void transferredOfferAndItsVideosBelongOnlyToTheCurrentOwnersSource() {
        String previousSource = create();
        String newSource = create();
        Actor owner = fundedCustomer(FUNDS);
        track(previousSource, owner, 1);
        UUID campaign = launchCampaign(owner);
        Actor recipient = fundedCustomer(FUNDS);
        track(newSource, recipient, 0);
        assertThat(funnel(row(previousSource, "")).campaigns()).isOne();
        postAs(superAdmin(), Map.of("userId", recipient.id(), "budgetKopecks", BUDGET),
                "/api/superadmin/campaigns/{id}/transfer", campaign).andExpect(status().isOk());
        video(newCreator(), campaign, "APPROVED", 412);

        TrafficFunnel previous = funnel(row(previousSource, ""));
        assertThat(previous.advertisersWithCampaigns()).isZero();
        assertThat(previous.campaignVideos()).isZero();
        assertThat(previous.campaignViews()).isZero();
        TrafficFunnel current = funnel(row(newSource, "?days=7"));
        assertThat(current.advertisersWithCampaigns()).isOne();
        assertThat(current.advertisersWithActiveCampaigns()).isOne();
        assertThat(current.campaigns()).isOne();
        assertThat(current.campaignVideos()).isOne();
        assertThat(current.campaignViews()).isEqualTo(412L);
    }

    @Test
    void usesClickDateEvenWhenRegistrationAndVideoAreRecentAndLinkIsPaused() {
        String source = create();
        Actor author = newCreator();
        track(source, author, 8);
        patchAs(superAdmin(), Map.of("enabled", false), LINKS + "/" + source).andExpect(status().isNoContent());
        video(author, launchCampaign(fundedCustomer(FUNDS)), "PENDING", 125);
        assertThat(funnel(row(source, "?days=7"))).isEqualTo(TrafficFunnel.EMPTY);
        JsonNode month = row(source, "?days=30");
        assertThat(month.required("periodVisits").asInt()).isEqualTo(1);
        assertThat(funnel(month).creatorRegistrations()).isEqualTo(1);
        assertThat(funnel(month).videoViews()).isEqualTo(125);
    }

    @Test
    void countsOnlyLaterSessionsAndRemovesAccountLinkOnWithdrawalOrExpiry() {
        String source = create();
        Actor creator = newCreator();
        Actor advertiser = newCustomer();
        track(source, creator, 3);
        track(source, advertiser, 3);
        getAs(null, CONSENT).andExpect(status().isUnauthorized());
        deleteAs(null, CONSENT).andExpect(status().isUnauthorized());
        assertThat(getAs(creator.token(), CONSENT).json().asBoolean()).isTrue();
        getAs(creator.token(), "/api/auth/me").andExpect(status().isOk());
        assertThat(funnel(row(source, "")).returnedCreators()).isZero();

        jdbc.update("update traffic_registration set registered_at=now()-interval '25 hours' where user_id in (?,?)",
                creator.id(), advertiser.id());
        for (Actor actor : new Actor[]{creator, advertiser, creator}) {
            getAs(actor.token(), "/api/auth/me").andExpect(status().isOk());
        }
        TrafficFunnel both = funnel(row(source, ""));
        assertThat(both.returnedCreators()).isOne();
        assertThat(both.returnedAdvertisers()).isOne();

        deleteAs(creator.token(), CONSENT).andExpect(status().isNoContent());
        deleteAs(creator.token(), CONSENT).andExpect(status().isNoContent());
        assertThat(getAs(creator.token(), CONSENT).json().asBoolean()).isFalse();
        assertThat(funnel(row(source, "")).creatorRegistrations()).isZero();
        assertThat(funnel(row(source, "")).advertiserRegistrations()).isOne();
        jdbc.update("update traffic_visit set visited_at=now()-interval '13 months' where code=?", source);
        assertThat(funnel(row(source, ""))).isEqualTo(TrafficFunnel.EMPTY);
        analytics.expire();
        assertThat(longColumn("select count(*) from traffic_registration where user_id=?", advertiser.id())).isZero();
        assertThat(row(source, "").required("totalVisits").asInt()).isEqualTo(2);
    }

    @Test
    void telegramLinkUsesStudioBotAndTheSameSourceCode() {
        String source = create();
        TrafficLinkDTO link = json.convertValue(row(source, ""), TrafficLinkDTO.class);
        assertThat(link.withBot("offer_test_bot").telegramUrl()).isEqualTo("https://t.me/offer_test_bot?start=src_" + source);
        assertThat(link.withBot(null)).isSameAs(link);
    }

    private String create() {
        JsonNode link = postAs(superAdmin(), Map.of("name", "Трафик " + UUID.randomUUID()), LINKS)
                .andExpect(status().isCreated()).json();
        assertThat(funnel(link)).isEqualTo(TrafficFunnel.EMPTY);
        return link.required("code").asText();
    }

    private UUID click(String source) {
        UUID eventId = UUID.randomUUID();
        postAs(null, Map.of("eventId", eventId), "/api/public/traffic-links/{code}/visit", source)
                .andExpect(status().isNoContent());
        return eventId;
    }

    private void track(String source, Actor user, int daysAgo) {
        UUID eventId = click(source);
        jdbc.update("update traffic_visit set visited_at=now()-(? * interval '1 day') where event_id=?", daysAgo, eventId);
        jdbc.update("""
                insert into traffic_registration (event_id, user_id, role, registered_at, via_telegram)
                select ?, id, role, now(), false from users where id=?
                """, eventId, user.id());
    }

    private void video(Actor actor, UUID campaign, String status, long views) {
        UUID id = submittedApplication(actor, campaign);
        jdbc.update("update application set status=?, views=? where id=?", status, views, id);
    }

    private TrafficFunnel funnel(JsonNode row) {
        return json.convertValue(row.required("funnel"), TrafficFunnel.class);
    }

    private JsonNode row(String code, String query) {
        for (JsonNode row : getAs(superAdmin(), LINKS + query).andExpect(status().isOk()).json()) {
            if (code.equals(row.required("code").asText())) {
                return row;
            }
        }
        throw new AssertionError("Нет ссылки " + code);
    }
}
