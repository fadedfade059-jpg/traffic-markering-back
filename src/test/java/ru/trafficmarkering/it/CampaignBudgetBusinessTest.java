package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.service.application.ApplicationService;
import ru.trafficmarkering.service.views.ViewCount;
import ru.trafficmarkering.service.views.ViewCountProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.CopyObjectResult;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Видимость активного оффера, доступность подачи и сохранность уже принятых работ. */
class CampaignBudgetBusinessTest extends CreatorFlowSupport {
    private static final String APPLY = "/api/applications";
    private static final String VIDEO = APPLY + "/{id}/video";
    private static final String QUOTE = APPLY + "/{id}/quote";
    private static final String SUBMIT = APPLY + "/{id}/submit";
    private static final String STATS = "stats-recordings/budget.mp4";
    private static final long LIMIT = 12 * RATE; // Ровно одна работа с 12 000 просмотров.

    @MockBean(name = "budgetVideoCounter") private ViewCountProvider counter;
    @MockBean private S3Client s3;
    @Autowired private ApplicationService applications;

    @BeforeEach
    void counter() {
        when(counter.platform()).thenReturn(Platform.YOUTUBE_SHORTS);
        when(counter.source()).thenReturn(ViewSource.YOUTUBE_API);
        when(counter.isConfigured()).thenReturn(true);
        when(counter.fetchViews(anyLong(), anyCollection())).thenAnswer(call -> {
            Collection<String> urls = call.getArgument(1);
            return Map.of(urls.iterator().next(), ViewCount.total(12_000L));
        });
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1})
    void activeOfferStaysVisibleButRejectsNewWorkAtOrAboveLimit(long overspend) {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaign = launchCampaign(customer);
        Actor creator = connectedCreator();
        Actor newcomer = connectedCreator();
        UUID draft = takeOffer(creator, campaign);
        // Граничные данные, включая старую запись с превышением лимита на одну копейку.
        jdbc.update("update campaign set spent_kopecks=? where id=?", BUDGET + overspend, campaign);
        var before = work(draft);
        var money = finances(campaign);

        assertBoard(null, campaign, 0);
        assertBoard(creator.token(), campaign, 0);
        assertDraft(creator, draft, true);
        exhausted(postAs(newcomer.token(), Map.of("campaignId", campaign), APPLY));
        exhausted(postAs(newcomer.token(), Map.of("campaignId", campaign, "videoUrl", shortsUrl(),
                "statsRecordingKey", STATS), APPLY));
        exhausted(putAs(creator.token(), video(), VIDEO, draft));

        verify(counter, never()).fetchViews(anyLong(), anyCollection());
        assertThat(work(draft)).isEqualTo(before);
        assertThat(longColumn("select count(*) from application where campaign_id=?", campaign)).isEqualTo(1);
        assertThat(snapshots(draft)).isZero();
        assertThat(finances(campaign)).isEqualTo(money);
    }

    @Test
    void approvalUsesLastFundsAndTopUpReopensDraftAndNewApplicationsWithoutChargingAgain() {
        Actor customer = fundedCustomer(FUNDS);
        Map<String, Object> offer = campaignFields();
        offer.put("budgetKopecks", LIMIT);
        UUID campaign = launchCampaign(customer, offer);
        Actor author = connectedCreator();
        Actor creator = connectedCreator();
        UUID draft = takeOffer(creator, campaign);
        UUID accepted = takeOffer(author, campaign);
        putAs(author.token(), video(), VIDEO, accepted).andExpect(status().isOk());
        decide(customer, accepted, "APPROVED", null).andExpect(status().isOk());
        assertBoard(null, campaign, 0);
        assertDraft(creator, draft, true);
        assertApproved(author, accepted);
        var request = video();
        exhausted(putAs(creator.token(), request, VIDEO, draft));

        offer.put("budgetKopecks", 2 * LIMIT);
        putAs(customer.token(), offer, "/api/campaigns/{id}", campaign).andExpect(status().isOk())
                .andExpect(jsonPath("$.spentKopecks").value((int) LIMIT))
                .andExpect(jsonPath("$.remainingKopecks").value((int) LIMIT));
        assertBoard(null, campaign, LIMIT);
        assertBoard(creator.token(), campaign, LIMIT);
        assertDraft(creator, draft, false);
        assertThat(longColumn("select balance_kopecks from wallet where user_id=?", customer.id()))
                .isEqualTo(FUNDS - 2 * LIMIT);
        var toppedUp = finances(campaign);
        takeOffer(newCreator(), campaign);
        putAs(creator.token(), request, VIDEO, draft).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(snapshots(draft)).isEqualTo(1);
        assertApproved(author, accepted);
        assertThat(finances(campaign)).isEqualTo(toppedUp);
    }

    @Test
    void snapshotCannotBeRequotedOrSubmittedIfAnotherWorkUsedTheBalance() {
        Actor customer = fundedCustomer(FUNDS);
        Map<String, Object> offer = campaignFields();
        offer.put("paymentModel", "SNAPSHOT");
        offer.put("budgetKopecks", LIMIT);
        UUID campaign = launchCampaign(customer, offer);
        Actor creator = connectedCreator();
        UUID draft = takeOffer(creator, campaign);
        long snapshot = quote(creator, draft);

        Actor author = connectedCreator();
        UUID accepted = takeOffer(author, campaign);
        submit(author, accepted, quote(author, accepted)).andExpect(status().isOk());
        decide(customer, accepted, "APPROVED", null).andExpect(status().isOk());
        assertApproved(author, accepted);
        assertDraft(creator, draft, true);
        var before = work(draft);
        var money = finances(campaign);
        clearInvocations(counter);

        exhausted(postAs(creator.token(), Map.of("videoUrl", shortsUrl()), QUOTE, draft));
        exhausted(submit(creator, draft, snapshot));
        verify(counter, never()).fetchViews(anyLong(), anyCollection());
        assertThat(work(draft)).isEqualTo(before);
        assertThat(snapshots(draft)).isEqualTo(1);
        assertThat(finances(campaign)).isEqualTo(money);

        offer.put("budgetKopecks", 2 * LIMIT);
        putAs(customer.token(), offer, "/api/campaigns/{id}", campaign).andExpect(status().isOk());
        assertDraft(creator, draft, false);
        var toppedUp = finances(campaign);
        submit(creator, draft, quote(creator, draft)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
        assertApproved(author, accepted);
        assertThat(finances(campaign)).isEqualTo(toppedUp);
    }

    @Test
    void alreadySubmittedWorkCanStillReceiveCorrectedEvidenceWhenBudgetIsExhausted() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
                .contentLength(2048L).contentType("video/mp4").eTag("upload").build());
        when(s3.copyObject(any(CopyObjectRequest.class))).thenReturn(CopyObjectResponse.builder()
                .copyObjectResult(CopyObjectResult.builder().eTag("stored").build()).build());
        Actor customer = fundedCustomer(FUNDS);
        UUID campaign = launchCampaign(customer, Map.of("budgetKopecks", LIMIT));
        Actor creator = connectedCreator();
        UUID pending = takeOffer(creator, campaign);
        putAs(creator.token(), video(), VIDEO, pending).andExpect(status().isOk());
        Actor author = connectedCreator();
        UUID accepted = takeOffer(author, campaign);
        putAs(author.token(), video(), VIDEO, accepted).andExpect(status().isOk());
        decide(customer, accepted, "APPROVED", null).andExpect(status().isOk());
        assertBoard(creator.token(), campaign, 0);
        var money = finances(campaign);
        var before = work(pending);

        applications.requestRevision(pending, "Покажите географию просмотров");
        JsonNode mine = myApplication(creator, pending);
        assertThat(mine.hasNonNull("revisionRequestedAt")).isTrue();
        assertThat(mine.required("campaignBudgetExhausted").booleanValue()).isFalse();
        String upload = postAs(creator.token(), Map.of("filename", "stats.mp4", "contentType", "video/mp4",
                "revisionCount", 1), APPLY + "/{id}/revision/presign", pending)
                .andExpect(status().isOk()).json().required("key").asText();
        putAs(creator.token(), Map.of("statsRecordingKey", upload, "revisionCount", 1),
                APPLY + "/{id}/revision", pending).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(myApplication(creator, pending).hasNonNull("revisionRequestedAt")).isFalse();
        var after = work(pending);
        assertThat(after.get("stats_recording_key")).isNotEqualTo(before.get("stats_recording_key"));
        for (String field : new String[]{"video_url", "submitted_at", "views", "accrued_kopecks", "credited_kopecks"}) {
            assertThat(after.get(field)).as(field).isEqualTo(before.get(field));
        }
        assertThat(snapshots(pending)).isEqualTo(1);
        assertApproved(author, accepted);
        assertThat(finances(campaign)).isEqualTo(money);
    }

    private void assertBoard(String token, UUID campaign, long remaining) {
        String publicId = stringColumn("select public_id from campaign where id=?", campaign);
        JsonNode list = getAs(token, "/api/public/campaigns").andExpect(status().isOk()).json();
        JsonNode card = StreamSupport.stream(list.spliterator(), false)
                .filter(row -> publicId.equals(row.path("publicId").asText())).findFirst().orElseThrow();
        assertThat(card.required("remainingKopecks").asLong()).isEqualTo(remaining);
        assertThat(card.required("budgetExhausted").isBoolean()).isTrue();
        assertThat(card.required("budgetExhausted").booleanValue()).isEqualTo(remaining == 0);
        getAs(token, "/api/public/campaigns/{id}", publicId).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.remainingKopecks").value((int) remaining))
                .andExpect(jsonPath("$.budgetExhausted").value(remaining == 0))
                .andExpect(jsonPath("$.acceptingApplications").value(remaining > 0));
    }

    private void assertDraft(Actor creator, UUID draft, boolean exhausted) {
        JsonNode mine = myApplication(creator, draft);
        assertThat(mine.required("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(mine.required("campaignBudgetExhausted").isBoolean()).isTrue();
        assertThat(mine.required("campaignBudgetExhausted").booleanValue()).isEqualTo(exhausted);
    }

    private void assertApproved(Actor author, UUID id) {
        JsonNode approved = myApplication(author, id);
        assertThat(approved.required("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.required("accruedKopecks").asLong()).isEqualTo(LIMIT);
    }

    private void exhausted(Resp response) {
        response.andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(startsWith("Бюджет исчерпан")));
    }

    private Actor connectedCreator() {
        Actor creator = newCreator();
        connectAccount(creator, "YOUTUBE_SHORTS", 5_000L);
        return creator;
    }

    private Map<String, Object> video() {
        return Map.of("videoUrl", shortsUrl(), "statsRecordingKey", STATS);
    }

    private long quote(Actor creator, UUID id) {
        return postAs(creator.token(), Map.of("videoUrl", shortsUrl()), QUOTE, id)
                .andExpect(status().isOk()).json().required("snapshotId").asLong();
    }

    private Resp submit(Actor creator, UUID id, long snapshotId) {
        return postAs(creator.token(), Map.of("snapshotId", snapshotId, "withLink", false, "withPromo", false,
                "statsRecordingKey", STATS), SUBMIT, id);
    }

    private long snapshots(UUID id) {
        return longColumn("select count(*) from application_view_snapshot where application_id=?", id);
    }

    private Map<String, Object> work(UUID id) {
        return jdbc.queryForMap("select * from application where id=?", id);
    }

    private Map<String, Object> finances(UUID campaign) {
        return jdbc.queryForMap("""
                select c.budget_kopecks, c.spent_kopecks, w.balance_kopecks,
                       (select count(*) from wallet_transaction t where t.wallet_id=w.id) as postings
                from campaign c join wallet w on w.user_id=c.customer_id where c.id=?
                """, campaign);
    }
}
