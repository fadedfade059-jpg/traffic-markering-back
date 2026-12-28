package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.mock.mockito.MockBean;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.service.views.ViewCount;
import ru.trafficmarkering.service.views.ViewCountProvider;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SubmissionTermsBusinessTest extends CreatorFlowSupport {

    private static final String REVIEW = "/api/admin/fraud/applications/{id}/earnings?campaignId={campaign}";
    private static final String RESTORE = "/api/admin/fraud/applications/{id}/earnings/restore?campaignId={campaign}";
    private static final String VIDEO = "/api/applications/{id}/video";
    private static final String RECORDING = "stats-recordings/terms.mp4";

    // Подменяем только внешний счётчик. Проверка, запись замера и постановка в очередь идут штатно.
    @MockBean(name = "termsVideoCounter")
    private ViewCountProvider counter;
    private long views;

    @BeforeEach
    void configureCounter() {
        when(counter.platform()).thenReturn(Platform.YOUTUBE_SHORTS);
        when(counter.source()).thenReturn(ViewSource.YOUTUBE_API);
        when(counter.isConfigured()).thenReturn(true);
        when(counter.fetchViews(anyLong(), anyCollection())).thenAnswer(call -> {
            Collection<String> urls = call.getArgument(1);
            return Map.of(urls.iterator().next(), ViewCount.total(views));
        });
    }

    @Test
    void editsPreserveBothApprovedAndPendingWorksButNewSubmissionsUseNewTerms() {
        Actor customer = fundedCustomer(FUNDS);
        Map<String, Object> offer = campaignFields();
        offer.put("minPaidViews", 3_000L);
        offer.put("maxPaidViews", 4_000L);
        offer.put("ratePerThousandKopecks", 100L);
        UUID campaign = launchCampaign(customer, offer);

        Actor first = connectedCreator();
        UUID approved = submit(first, campaign, 3_820L);
        decide(customer, approved, "APPROVED", null).andExpect(status().isOk());
        assertThat(accrued(approved)).isEqualTo(382L);

        Actor second = connectedCreator();
        UUID pending = takeOffer(second, campaign);
        views = 8_000L;
        putAs(second.token(), video(), VIDEO, pending).andExpect(status().isOk());
        assertThat(accrued(pending)).isZero();

        Actor third = connectedCreator();
        UUID draft = takeOffer(third, campaign);
        offer.put("minPaidViews", 5_000L);
        offer.put("maxPaidViews", 10_000L);
        offer.put("ratePerThousandKopecks", 200L);
        putAs(customer.token(), offer, "/api/campaigns/{id}", campaign).andExpect(status().isOk());

        JsonNode quote = getAs(superAdmin(), REVIEW, approved, campaign).andExpect(status().isOk()).json();
        assertThat(quote.required("termsSource").asText()).isEqualTo("SUBMISSION");
        assertThat(quote.required("minPaidViews").asLong()).isEqualTo(3_000L);
        assertThat(quote.required("currentMinPaidViews").asLong()).isEqualTo(5_000L);
        assertThat(quote.required("totalKopecks").asLong()).isEqualTo(382L);
        assertThat(quote.required("canRestore").asBoolean()).isFalse();
        decide(customer, pending, "APPROVED", null).andExpect(status().isOk());
        assertThat(accrued(pending)).isEqualTo(400L);

        // Черновик взят до правки, но ролик впервые отправляется после неё.
        Map<String, Object> video = video();
        views = 4_999L;
        putAs(third.token(), video, VIDEO, draft).andExpect(status().isBadRequest());
        assertThat(myApplication(third, draft).required("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(longColumn("select count(*) from application_view_snapshot where application_id=?", draft)).isZero();
        views = 5_000L;
        putAs(third.token(), video, VIDEO, draft).andExpect(status().isOk());
        decide(customer, draft, "APPROVED", null).andExpect(status().isOk());
        assertThat(accrued(draft)).isEqualTo(1_000L);
        assertThat(accrued(approved)).isEqualTo(382L);
        assertThat(spent(campaign)).isEqualTo(1_782L);

        credit();
        assertThat(balance(first)).isZero();
        ageSnapshots(approved, Duration.ofDays(8));
        ageSnapshots(pending, Duration.ofDays(8));
        credit();
        assertThat(balance(first)).isEqualTo(382L);
        assertThat(balance(second)).isEqualTo(400L);
        assertThat(balance(third)).isZero();
        assertThat(spent(campaign)).isEqualTo(1_782L);
    }

    @Test
    void verifiedLegacyTotalIsReservedOnceAndPaysOnlyAfterHold() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = connectedCreator();
        UUID campaign = launchCampaign(customer, Map.of("minPaidViews", 3_000L, "ratePerThousandKopecks", 100L));
        UUID id = submit(creator, campaign, 3_820L);
        decide(customer, id, "APPROVED", null).andExpect(status().isOk());
        assertThat(accrued(id)).isEqualTo(382L);

        // Состояние до исправления: новый порог уже обнулил незачисленную сумму.
        jdbc.update("update campaign set min_paid_views=5000, spent_kopecks=0 where id=?", campaign);
        jdbc.update("update application set terms_source='LEGACY', terms_min_views=5000, accrued_kopecks=0 where id=?", id);
        String admin = newStaff(Role.ADMIN).token();
        String root = superAdmin();
        String evidence = "Архив проверки. Подтверждена итоговая сумма до изменения условий.";
        Map<String, Object> request = Map.of("verifiedTotalKopecks", 382L, "evidence", evidence);
        postAs(admin, request, RESTORE, id, campaign).andExpect(status().isForbidden());

        assertThat(getAs(admin, "/api/admin/fraud/applications?filter=legacy").andExpect(status().isOk())
                .json().findValuesAsText("id")).contains(id.toString());
        postAs(root, Map.of("verifiedTotalKopecks", 383L, "evidence", evidence), RESTORE, id, campaign)
                .andExpect(status().isBadRequest());
        postAs(root, Map.of("verifiedTotalKopecks", 382L, "evidence", " "), RESTORE, id, campaign)
                .andExpect(status().isBadRequest());
        JsonNode old = getAs(root, REVIEW, id, campaign).andExpect(status().isOk()).json();
        assertThat(old.required("canRestore").asBoolean()).isTrue();
        assertThat(old.required("restorationLimitKopecks").asLong()).isEqualTo(382L);
        assertThat(old.required("totalKopecks").asLong()).isZero();

        JsonNode preview = postAs(root, request, RESTORE, id, campaign).andExpect(status().isOk()).json();
        assertThat(preview.required("totalKopecks").asLong()).isEqualTo(382L);
        assertThat(preview.required("creditNowKopecks").asLong()).isZero();
        assertThat(accrued(id)).isZero();
        assertThat(spent(campaign)).isZero();

        postAs(root, Map.of("verifiedTotalKopecks", 382L, "evidence", evidence + " Дополнение", "confirmation", preview),
                RESTORE, id, campaign).andExpect(status().isConflict());
        postAs(root, preview, REVIEW, id, campaign).andExpect(status().isConflict());
        assertThat(accrued(id)).isZero();
        Map<String, Object> confirm = Map.of("verifiedTotalKopecks", 382L, "evidence", evidence, "confirmation", preview);
        postAs(root, confirm, RESTORE, id, campaign).andExpect(status().isOk());
        postAs(root, confirm, RESTORE, id, campaign).andExpect(status().isConflict());
        assertThat(accrued(id)).isEqualTo(382L);
        assertThat(spent(campaign)).isEqualTo(382L);
        credit();
        assertThat(balance(creator)).isZero();
        ageSnapshots(id, Duration.ofDays(8));
        credit();
        credit();
        assertThat(balance(creator)).isEqualTo(382L);
        assertThat(longColumn("select count(*) from earning_source where application_id=?", id)).isEqualTo(1L);
        assertThat(longColumn("select count(*) from application_accrual_history where application_id=? "
                + "and previous_kopecks=0 and accrued_kopecks=382 and restored_by is not null", id)).isEqualTo(1L);
        assertThat(getAs(admin, "/api/admin/fraud/applications?filter=legacy").andExpect(status().isOk())
                .json().findValuesAsText("id")).doesNotContain(id.toString());
    }

    @Test
    void reviewScopeExcludesOverpaidUnknownAndFrozenCases() throws java.io.IOException {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = connectedCreator();
        UUID campaign = launchCampaign(customer, Map.of("minPaidViews", 3_000L, "ratePerThousandKopecks", 75L));
        UUID id = submit(creator, campaign, 3_820L);
        decide(customer, id, "APPROVED", null).andExpect(status().isOk());
        assertThat(accrued(id)).isEqualTo(286L);

        jdbc.update("update campaign set min_paid_views=5000, spent_kopecks=0 where id=?", campaign);
        jdbc.update("update application set terms_source='LEGACY', terms_min_views=5000, legacy_reserved_kopecks=0,"
                + " accrued_kopecks=0 where id=?", id);
        // Имитируем запись, которая уже была нулевой до установки журнала V73.
        jdbc.update("delete from application_accrual_history where application_id=?", id);
        String sql = new org.springframework.core.io.ClassPathResource("checks/eligible.sql")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        java.util.function.LongSupplier approved = () -> longColumn(
                "select coalesce(sum(amount),0) from (" + sql + ") r where r.id=?", id);
        assertThat(approved.getAsLong()).isEqualTo(286L);
        jdbc.update("update application set fraud_status='SUSPICIOUS' where id=?", id);
        assertThat(approved.getAsLong()).isZero();
        jdbc.update("update application set fraud_status='VERIFIED', payout_reduction_percent=20,"
                + " payout_reduction_reason='Решение проверяющего' where id=?", id);
        assertThat(approved.getAsLong()).isZero();
        jdbc.update("update application set payout_reduction_percent=null, payout_reduction_reason=null where id=?", id);
        assertThat(approved.getAsLong()).isEqualTo(286L);
        jdbc.update("update campaign set budget_kopecks=285 where id=?", campaign);
        assertThat(approved.getAsLong()).isZero();
        jdbc.update("update campaign set budget_kopecks=286 where id=?", campaign);
        assertThat(approved.getAsLong()).isEqualTo(286L);
        jdbc.update("update application set terms_max_views=3750 where id=?", id);
        assertThat(approved.getAsLong()).isEqualTo(281L);
        jdbc.update("update application set terms_source='SUBMISSION' where id=?", id);
        assertThat(approved.getAsLong()).isZero();
    }

    private Actor connectedCreator() {
        Actor creator = newCreator();
        connectAccount(creator, "YOUTUBE_SHORTS", 3_000L);
        return creator;
    }

    private Map<String, Object> video() {
        return Map.of("videoUrl", shortsUrl(), "statsRecordingKey", RECORDING);
    }

    private UUID submit(Actor creator, UUID campaign, long count) {
        views = count;
        JsonNode row = postAs(creator.token(), Map.of("campaignId", campaign, "videoUrl", shortsUrl(),
                "statsRecordingKey", RECORDING), "/api/applications").andExpect(status().isCreated()).json();
        return UUID.fromString(row.required("id").asText());
    }

    private void credit() {
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
    }

    private long accrued(UUID id) {
        return longColumn("select accrued_kopecks from application where id=?", id);
    }

    private long spent(UUID id) {
        return longColumn("select spent_kopecks from campaign where id=?", id);
    }

    private long balance(Actor creator) {
        return getAs(creator.token(), "/api/earnings").andExpect(status().isOk()).json()
                .required("balanceKopecks").asLong();
    }
}
