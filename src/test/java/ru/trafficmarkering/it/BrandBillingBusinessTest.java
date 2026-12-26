package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.brand.BrandBilling;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.service.moderation.ModerationQueue;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.ModerationAssignmentRepository;
import ru.trafficmarkering.util.VideoUrls;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrandBillingBusinessTest extends CreatorFlowSupport {
    @Autowired BrandBilling billing;
    @Autowired ModerationQueue queue;
    @Autowired ModerationAssignmentRepository assignments;
    @Autowired EntityManager entities;
    @Autowired TransactionTemplate tx;
    @Autowired GetterCampaign campaigns;
    private Actor reviewer;

    @BeforeEach
    void prepareReviewer() {
        reviewer = newStaff(Role.ADMIN);
    }

    @Test
    void preservesSeriesAcrossCharactersAndSettlesEachApplicationOnce() {
        Actor owner = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        postAs(creator.token(), Map.of("campaignId", campaign), "/api/applications")
                .andExpect(status().isConflict());
        UUID first = submit(campaign, creator, 1_249, 500, Duration.ZERO);
        UUID second = submit(campaign, creator, 50_000, 900, Duration.ZERO);
        // Один резерв за серию. Условие второй героини его не меняет.
        assertThat(billing.reserved(campaign)).isEqualTo(2_500);
        moderate(reviewer, first, "APPROVED", null).andExpect(status().isOk());
        assertThat(billing.reserved(campaign)).isEqualTo(1_500);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(500);
        moderate(reviewer, second, "APPROVED", null).andExpect(status().isOk());
        moderate(reviewer, second, "APPROVED", null).andExpect(status().isConflict());
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select brand_bonus_kopecks from application where id=?", second)).isEqualTo(500);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
        UUID third = submit(campaign, creator, 1_249, 900, Duration.ZERO);
        assertThat(billing.reserved(campaign)).isEqualTo(1_000);
        moderate(reviewer, third, "REJECTED", "Другой ролик").andExpect(status().isOk());
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
    }

    @Test
    void cannotReleasePendingPaymentOrSeriesUntilRejection() {
        Actor owner = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID work = submit(campaign, creator, 10_000, 12_000, Duration.ZERO);
        Map<String, Object> update = campaignFields();
        update.put("brandAccounts", true);
        update.put("budgetKopecks", 10_000L);
        putAs(owner.token(), update, "/api/campaigns/{id}", campaign).andExpect(status().isBadRequest());
        deleteAs(owner.token(), "/api/campaigns/{id}", campaign).andExpect(status().isConflict());
        assertThat(longColumn("select budget_kopecks from campaign where id=?", campaign)).isEqualTo(BUDGET);
        assertThat(billing.reserved(campaign)).isEqualTo(13_000L);
        moderate(reviewer, work, "REJECTED", "Не выполнены условия").andExpect(status().isOk());
        putAs(owner.token(), update, "/api/campaigns/{id}", campaign).andExpect(status().isOk());
        assertThat(longColumn("select budget_kopecks from campaign where id=?", campaign)).isEqualTo(10_000L);
        assertThat(billing.reserved(campaign)).isZero();
    }

    @Test
    void deadlineAndBudgetAreExclusiveGuardsAndRollbackTheWholeTransaction() {
        Actor owner = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, BUDGET, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("бюджета");
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, 500, Duration.ofDays(7)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("время");
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select count(*) from brand_series where campaign_id=?", campaign)).isZero();
    }

    @Test
    void unverifiedLinkOrChangedReviewTimestampCannotCreateBillableWork() {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, 500, Duration.ZERO, false, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("не подтверждена");
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, 500, Duration.ofHours(167), true, true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("не подтверждена");
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select count(*) from brand_task where campaign_id=?", campaign)).isZero();
        assertThat(longColumn("select count(*) from application where campaign_id=?", campaign)).isZero();
    }

    @Test
    void previewKeepsHistoricalTermsAndSeriesBonusWhenReducingAndCreditingAfterHold() {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator(), admin = newStaff(Role.ADMIN);
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID first = submit(campaign, creator, 1_249, 500, Duration.ZERO);
        UUID second = submit(campaign, creator, 50_000, 900, Duration.ZERO);
        moderate(reviewer, first, "APPROVED", null).andExpect(status().isOk());
        Map<String, Object> update = campaignFields();
        update.put("brandAccounts", true);
        update.put("ratePerThousandKopecks", 23_000);
        update.put("minPaidViews", 100_000);
        putAs(owner.token(), update, "/api/campaigns/{id}", campaign).andExpect(status().isOk());
        UUID profile = jdbc.queryForObject("""
                select s.profile_id from brand_slot s join brand_task t on s.task_id=t.id where t.application_id=?
                """, UUID.class, second);
        postAs(creator.token(), Map.of("profileId", profile), "/api/brand/{id}/archive", campaign)
                .andExpect(status().isOk());
        assertThat(billing.reserved(campaign)).isEqualTo(1_500);
        postViews(second, 99_999, null).andExpect(status().isConflict());
        assertThat(myApplication(creator, second).has("brandPreview")).isFalse();
        attachManualRecording(second);
        assertThat(myApplication(creator, second).path("statsRecordingUrl").isTextual()).isTrue();
        for (Actor viewer : List.of(owner, admin)) {
            var rows = getAs(viewer.token(), "/api/campaigns/{id}/applications", campaign)
                    .andExpect(status().isOk()).json();
            assertThat(rows).hasSize(2);
            for (var row : rows) {
                assertThat(row.path("statsRecordingUrl").isTextual()).isFalse();
                assertThat(row.has("brandPreview")).isFalse();
            }
        }
        decide(owner, second, "APPROVED", null).andExpect(status().isForbidden());
        decide(owner, second, "REJECTED", "Нет").andExpect(status().isForbidden());
        moderate(owner, second, "APPROVED", null).andExpect(status().isForbidden());
        var queueRows = getAs(admin.token(), "/api/admin/moderation/applications").andExpect(status().isOk()).json();
        var pending = StreamSupport.stream(queueRows.spliterator(), false)
                .filter(row -> second.toString().equals(row.path("id").asText())).findFirst().orElseThrow();
        assertThat(pending.path("ratePerThousandKopecks").asLong()).isEqualTo(401);
        assertThat(pending.path("statsRecordingUrl").isTextual()).isTrue();
        var preview = pending.path("brandPreview");
        assertThat(preview.path("cap").asLong()).isEqualTo(1_000);
        assertThat(preview.path("seriesBonus").asLong()).isEqualTo(500);
        assertThat(preview.path("total").asLong()).isEqualTo(1_500);
        assertThat(preview.path("billingViews").asLong()).isEqualTo(50_000);
        assertThat(preview.path("submittedAt").isTextual()).isTrue();
        assertThat(preview.path("originalUrl").isTextual()).isTrue();
        assertThat(preview.path("source").asText()).isEqualTo("MANUAL");
        assertThat(preview.path("proofConfirmed").asBoolean()).isFalse();
        String job=preview.path("brandTaskId").asText();
        var evidence=new java.util.HashMap<String,Object>();
        evidence.put("decision","CONFIRM_PROOF");
        evidence.put("originalSource",true);
        evidence.put("proofVersion",preview.path("proofVersion").asText());
        evidence.put("videoKey",preview.path("videoKey").asText());
        evidence.put("platform",preview.path("platform").asText());
        evidence.put("reason","Дата и показания проверены в записи");
        evidence.put("observedAt",Instant.parse(preview.path("capturedAt").asText()).plusSeconds(1).toString());
        evidence.put("observedViews",50000);
        postAs(admin.token(),evidence,"/api/brand/reviews/{id}",job).andExpect(status().isBadRequest());
        moderate(reviewer,second,"APPROVED",null).andExpect(status().isConflict());
        evidence.put("observedAt",preview.path("capturedAt").asText());
        evidence.put("observedViews",99999);
        postAs(admin.token(),evidence,"/api/brand/reviews/{id}",job).andExpect(status().isBadRequest());
        evidence.put("observedViews",50000);
        postAs(owner.token(),evidence,"/api/brand/reviews/{id}",job).andExpect(status().isBadRequest());
        postAs(admin.token(),evidence,"/api/brand/reviews/{id}",job).andExpect(status().isOk());
        postAs(admin.token(),evidence,"/api/brand/reviews/{id}",job).andExpect(status().isBadRequest());
        assertThat(longColumn("select count(*) from brand_proof_check where application_id=?",second)).isOne();
        assertThat(getAs(admin.token(),"/api/admin/moderation/applications").andExpect(status().isOk()).body())
                .contains("\"proofConfirmed\":true");
        assertThat(billing.reserved(campaign)).isEqualTo(1_500);
        long chat = chatId();
        long assignment = assign(second, chat);
        assertThat(queue.beginReduction(assignment, chat, 31)).isTrue();
        var draft = queue.previewReduction(chat, 31, 32, 25, "Тест снижения").orElseThrow();
        assertThat(draft.original()).isEqualTo(1_500);
        assertThat(draft.reduced()).isEqualTo(1_250);
        assertThat(queue.confirmReduction(assignment, chat, 32).done()).isTrue();
        assertThat(queue.confirmReduction(assignment, chat, 32).done()).isFalse();
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(1_750);
        assertThat(longColumn("select accrued_kopecks from application where id=?", second)).isEqualTo(1_250);
        ageSnapshots(second, Duration.ofDays(10));
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(longColumn("select credited_kopecks from application where id=?", second)).isZero();
        jdbc.update("update application set moderated_at=now()-interval '8 days' where id=?", second);
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(longColumn("select credited_kopecks from application where id=?", second)).isEqualTo(1_250);
        assertThat(longColumn("select credited_kopecks from application where id=?", first)).isZero();
        assertThat(longColumn("select sum(amount_kopecks) from wallet_transaction where type='EARNING' and campaign_id=?",
                campaign)).isEqualTo(1_250);
        assertThat(longColumn("select count(*) from wallet_transaction where type='EARNING' and campaign_id=?",
                campaign)).isOne();
    }

    @Test
    void cannotModerateOwnWorkFromAdminCustomerFraudOrLinkedManagerAccount() {
        Actor owner = fundedCustomer(FUNDS), creator = newStaff(Role.ADMIN);
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID work = submit(campaign, creator, 5_000, 500, Duration.ZERO);
        decide(newCustomer(), work, "APPROVED", null).andExpect(status().isForbidden());
        decide(owner, work, "APPROVED", null).andExpect(status().isForbidden());
        decide(owner, work, "REJECTED", "Вне очереди").andExpect(status().isForbidden());
        moderate(newCreator(), work, "APPROVED", null).andExpect(status().isForbidden());
        decide(creator, work, "APPROVED", null).andExpect(status().isForbidden());
        moderate(creator, work, "APPROVED", null).andExpect(status().isForbidden());
        patchAs(creator.token(), Map.of("decision", "VERIFIED"), "/api/admin/fraud/applications/{id}/review", work)
                .andExpect(status().isForbidden());
        assertThat(getAs(creator.token(), "/api/admin/moderation/applications").andExpect(status().isOk())
                .json().findValuesAsText("id")).doesNotContain(work.toString());
        long chat = chatId();
        long assignment = assign(work, chat);
        jdbc.update("""
                insert into studio_profile(user_id,telegram_id,telegram_linked_at) values (?,?,now())
                on conflict(user_id) do update set telegram_id=excluded.telegram_id,telegram_linked_at=now()
                """, creator.id(), chat);
        assertThat(assignments.deliveryCancelled(assignment, chat)).isTrue();
        assertThat(queue.decide(assignment, chat, ApplicationStatus.APPROVED, null).done()).isFalse();
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isZero();
        assertThat(billing.reserved(campaign)).isEqualTo(1_500);
        assertThat(stringColumn("select status from brand_task where application_id=?", work)).isEqualTo("SUBMITTED");
        moderate(reviewer, work, "REJECTED", "Не тот ролик").andExpect(status().isOk());
        assertThat(billing.reserved(campaign)).isZero();
    }

    @Test
    void rollbackAfterApprovalReturnsTheTaskAndSeriesToReservedState() {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID first = submit(campaign, creator, 1_249, 500, Duration.ZERO);
        UUID second = submit(campaign, creator, 50_000, 500, Duration.ZERO);
        moderate(reviewer, first, "APPROVED", null).andExpect(status().isOk());
        tx.executeWithoutResult(transaction -> {
            moderate(reviewer, second, "APPROVED", null).andExpect(status().isOk());
            entities.flush();
            assertThat(billing.reserved(campaign)).isZero();
            assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
            transaction.setRollbackOnly();
        });
        assertThat(billing.reserved(campaign)).isEqualTo(1_500);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(500);
        assertThat(longColumn("select count(awarded_id) from brand_series where campaign_id=?", campaign)).isZero();
        assertThat(stringColumn("select status from application where id=?", second)).isEqualTo("PENDING");
        assertThat(stringColumn("select status from brand_task where application_id=?", second)).isEqualTo("SUBMITTED");
        moderate(reviewer, second, "APPROVED", null).andExpect(status().isOk());
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
    }

    @Test
    void parallelModeratorDecisionsConsumeOneReserveAndOneBonus() throws Exception {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator(), admin = newStaff(Role.ADMIN);
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID first = submit(campaign, creator, 1_249, 500, Duration.ZERO);
        UUID second = submit(campaign, creator, 50_000, 500, Duration.ZERO);
        moderate(reviewer, first, "APPROVED", null).andExpect(status().isOk());
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return moderate(reviewer, second, "APPROVED", null).status();
            });
            var b = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return moderate(admin, second, "APPROVED", null).status();
            });
            assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
        assertThat(longColumn("select count(brand_bonus_kopecks) from application where campaign_id=?", campaign)).isOne();
        assertThat(longColumn("select count(awarded_id) from brand_series where campaign_id=?", campaign)).isOne();
    }

    @Test
    void shortBudgetStopsNewBookingsAndReleasesOnlyTheUnusedPartOfAnExistingOne() {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID first = submit(campaign, creator, 1_249, 9_000, Duration.ZERO);
        Map<String, Object> update = campaignFields();
        update.put("brandAccounts", true);
        update.put("budgetKopecks", 10_000L);
        putAs(owner.token(), update, "/api/campaigns/{id}", campaign).andExpect(status().isOk());
        assertThat(billing.reserved(campaign)).isEqualTo(10_000);
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, 9_000, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("бюджета");
        assertThat(billing.reserved(campaign)).isEqualTo(10_000);
        moderate(reviewer, first, "APPROVED", null).andExpect(status().isOk());
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(500);
        assertThat(billing.reserved(campaign)).isZero();
        // 9 500 свободно, но для того же креатора нужна и прежняя серия за 9 000.
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, 0, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("бюджета");
        update.put("budgetKopecks", 10_500L);
        putAs(owner.token(), update, "/api/campaigns/{id}", campaign).andExpect(status().isOk());
        UUID second = submit(campaign, creator, 10_000, 9_000, Duration.ZERO);
        moderate(reviewer, second, "APPROVED", null).andExpect(status().isOk());
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(10_500);
        assertThat(billing.reserved(campaign)).isZero();
    }

    @Test
    void ordinaryOfferStillUsesItsOwnAccrualAndHoldBeforeAndAfterBrandApproval() {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator();
        UUID ordinary = launchCampaign(owner);
        UUID work = submittedApplication(creator, ordinary);
        postViews(work, 1_000, null).andExpect(status().isOk());
        decide(owner, work, "APPROVED", null).andExpect(status().isOk());
        assertThat(longColumn("select accrued_kopecks from application where id=?", work)).isEqualTo(RATE);
        UUID brand = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID branded = submit(brand, creator, 1_249, 500, Duration.ZERO);
        moderate(reviewer, branded, "APPROVED", null).andExpect(status().isOk());
        postViews(work, 2_000, null).andExpect(status().isOk());
        ageSnapshots(work, Duration.ofDays(8));
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(longColumn("select credited_kopecks from application where id=?", work)).isEqualTo(2 * RATE);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", ordinary)).isEqualTo(2 * RATE);
        assertThat(longColumn("select credited_kopecks from application where id=?", branded)).isZero();
        assertThat(longColumn("select spent_kopecks from campaign where id=?", brand)).isEqualTo(500);
        assertThat(myApplication(creator, work).has("brandTaskId")).isFalse();
    }

    private void attachManualRecording(UUID second) {
        jdbc.update("update application set stats_recording_key=? where id=?", "brand-frozen/"+second+".mp4", second);
        jdbc.update("update application_view_snapshot set source='MANUAL' where application_id=?",second);
        jdbc.update("""
                update brand_task t set selected_platform=p.platform,captured_at=m.captured_at,views=m.views
                from brand_post p,application_view_snapshot m where t.application_id=? and m.application_id=t.application_id and p.task_id=t.id
                """,second);
        jdbc.update("""
                insert into brand_recording(upload_key,creator_id,task_id,platform,video_key,captured_at,expires_at,mime,frozen_key)
                select ?,t.creator_id,t.id,p.platform,p.video_key,t.captured_at,now()+interval '30 minutes','video/mp4',a.stats_recording_key
                from brand_task t join brand_post p on p.task_id=t.id join application a on a.id=t.application_id where t.application_id=?
                ""","uploaded/"+second,second);
    }

    private JsonNode stats(Actor owner, UUID campaign, UUID work, int days) {
        UUID character = jdbc.queryForObject("""
                select v.character_id from brand_task t join brand_video v on t.video_id=v.id where t.application_id=?
                """, UUID.class, work);
        var rows = postAs(owner.token(), Map.of("days", days), "/api/brand/{id}/stats", campaign)
                .andExpect(status().isOk()).json().path("stats");
        return StreamSupport.stream(rows.spliterator(), false)
                .filter(row -> character.toString().equals(row.path("characterId").asText())).findFirst().orElseThrow();
    }

    private JsonNode channel(JsonNode stats, String platform) {
        return StreamSupport.stream(stats.path("platforms").spliterator(), false)
                .filter(row -> platform.equals(row.path("platform").asText())).findFirst().orElseThrow();
    }

    @Test
    void mixedPublicationMetricsWaitForProofAndDistinguishApprovalFromCredit() {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID first = submit(campaign, creator, 1_249, 500, Duration.ZERO);
        moderate(reviewer, first, "APPROVED", null).andExpect(status().isOk());
        UUID work = submit(campaign, creator, 100_000, 900, Duration.ZERO);
        UUID task = jdbc.queryForObject("select brand_task_id from application where id=?", UUID.class, work);
        attachManualRecording(work);
        var measurement=jdbc.queryForMap("select video_key,submitted_at from application where id=?",work);
        postAs(reviewer.token(),Map.of("decision","CONFIRM_PROOF","originalSource",true,"platform","YOUTUBE_SHORTS",
                "proofVersion",jdbc.queryForObject("select proof_version from brand_recording where task_id=?",UUID.class,task).toString(),
                "videoKey",measurement.get("video_key"),"reason","Проверили дату записи и статистику",
                "observedViews",100000,"observedAt",((Timestamp)measurement.get("submitted_at")).toInstant().toString()),
                "/api/brand/reviews/{id}",task).andExpect(status().isOk());
        for (String platform : List.of("TIKTOK", "INSTAGRAM")) {
            UUID profile = UUID.randomUUID();
            jdbc.update("""
                    insert into brand_profile(id,creator_id,character_id,account_id,platform,external_id,username)
                    select ?,?,v.character_id,?,?,?,'fixture' from brand_task t join brand_video v on t.video_id=v.id
                    where t.id=?
                    """, profile, creator.id(), UUID.randomUUID(), platform, profile.toString(), task);
            jdbc.update("""
                    insert into brand_slot(task_id,video_id,platform,profile_id,slot)
                    select id,video_id,?,?,1 from brand_task where id=?
                    """, platform, profile, task);
            jdbc.update("""
                    insert into brand_post(task_id,platform,url,video_key,published_at,views,verified)
                    values (?,?,'https://example.test/fixture',?,now(),?,true)
                    """, task, platform, UUID.randomUUID().toString(), "TIKTOK".equals(platform) ? 300L : null);
        }
        var pending = stats(owner, campaign, work, 7);
        assertThat(pending.path("posts").asLong()).isEqualTo(3);
        assertThat(pending.path("creators").asLong()).isOne();
        assertThat(pending.path("measured").asLong()).isOne();
        assertThat(pending.path("views").asLong()).isEqualTo(300);
        assertThat(pending.path("average").asLong()).isEqualTo(300);
        assertThat(pending.path("review").asLong()).isOne();
        assertThat(channel(pending, "INSTAGRAM").path("topVideos")).isEmpty();
        assertThat(channel(pending, "INSTAGRAM").path("views").isNull()).isTrue();
        postAs(creator.token(), Map.of("days", 7), "/api/brand/{id}/stats", campaign).andExpect(status().isBadRequest());
        decide(owner, work, "APPROVED", null).andExpect(status().isForbidden());
        moderate(reviewer, work, "APPROVED", null).andExpect(status().isOk());
        var approved = stats(owner, campaign, work, 7);
        assertThat(approved.path("views").asLong()).isEqualTo(100_300);
        assertThat(approved.path("average").asLong()).isEqualTo(50_150);
        assertThat(approved.path("measured").asLong()).isEqualTo(2);
        assertThat(approved.path("approved").asLong()).isOne();
        assertThat(approved.path("approvedViews").asLong()).isEqualTo(100_000);
        assertThat(approved.path("accrued").asLong()).isEqualTo(1_500);
        assertThat(approved.path("seriesBonus").asLong()).isEqualTo(500);
        assertThat(approved.path("credited").asLong()).isZero();
        assertThat(approved.has("paidViews")).isFalse();
        assertThat(channel(approved, "TIKTOK").path("accrued").asLong()).isZero();
        assertThat(channel(approved, "YOUTUBE_SHORTS").path("accrued").asLong()).isEqualTo(1_500);
        jdbc.update("update brand_post set published_at=now()-interval '9 days' where task_id=?", task);
        jdbc.update("delete from campaign_platform where campaign_id=? and platform='YOUTUBE_SHORTS'", campaign);
        var late = stats(owner, campaign, work, 7);
        assertThat(late.path("posts").asLong()).isZero();
        assertThat(late.path("average").isNull()).isTrue();
        assertThat(channel(late, "YOUTUBE_SHORTS").path("accrued").asLong()).isEqualTo(1_500);
        assertThat(channel(late, "YOUTUBE_SHORTS").path("availableSlots").asLong()).isZero();
    }

    @Test
    void fraudBeforeAndAfterCreditAndRejectionReportDistinctBalances() {
        for (boolean afterCredit : List.of(false, true)) {
            Actor owner = fundedCustomer(FUNDS), creator = newCreator();
            UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
            UUID rejected = submit(campaign, creator, 10_000, 0, Duration.ZERO);
            moderate(reviewer, rejected, "REJECTED", "Нет подтверждения").andExpect(status().isOk());
            assertThat(billing.reserved(campaign)).isZero();
            assertThat(stats(owner, campaign, rejected, 0).path("accrued").asLong()).isZero();
            UUID work = submit(campaign, creator, 10_000, 0, Duration.ZERO);
            moderate(reviewer, work, "APPROVED", null).andExpect(status().isOk());
            if (afterCredit) {
                jdbc.update("update application set moderated_at=now()-interval '8 days' where id=?", work);
                postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
            }
            patchAs(reviewer.token(), Map.of("decision", "FRAUD", "comment", "Тестовый разбор"),
                    "/api/admin/fraud/applications/{id}/review", work).andExpect(status().isOk());
            var report = stats(owner, campaign, work, 0);
            assertThat(report.path("approved").asLong()).isZero();
            assertThat(report.path("approvedViews").isNull()).isTrue();
            assertThat(report.path("fraud").asLong()).isOne();
            assertThat(report.path("accrued").asLong()).isEqualTo(afterCredit ? 1_000L : 0L);
            assertThat(report.path("credited").asLong()).isEqualTo(afterCredit ? 1_000L : 0L);
            assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign))
                    .isEqualTo(afterCredit ? 1_000L : 0L);
        }
    }

    @Test
    void competingModeratorsMustReconfirmWhenTheOtherWorkConsumedTheSeriesBonus() {
        Actor owner = fundedCustomer(FUNDS), creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID first = submit(campaign, creator, 10_000, 500, Duration.ZERO);
        UUID second = submit(campaign, creator, 10_000, 500, Duration.ZERO);
        jdbc.update("update brand_series set goal=1 where campaign_id=?", campaign);
        jdbc.update("update brand_task set goal=1 where campaign_id=?", campaign);
        long chatA = chatId(), chatB = chatId();
        long a = assign(first, chatA), b = assign(second, chatB);
        assertThat(queue.beginReduction(a, chatA, 10)).isTrue();
        assertThat(queue.beginReduction(b, chatB, 10)).isTrue();
        for (long chat : List.of(chatA, chatB)) {
            var draft = queue.previewReduction(chat, 10, 11, 25, "Тест серии").orElseThrow();
            assertThat(draft.original()).isEqualTo(1_500);
            assertThat(draft.reduced()).isEqualTo(1_250);
        }
        assertThat(queue.confirmReduction(a, chatA, 11).done()).isTrue();
        var stale = queue.confirmReduction(b, chatB, 11);
        assertThat(stale.done()).isFalse();
        assertThat(stale.refreshReduction()).isTrue();
        assertThat(stringColumn("select status from application where id=?", second)).isEqualTo("PENDING");
        assertThat(longColumn("select accrued_kopecks from application where id=?", first)).isEqualTo(1_250);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(1_250);
        assertThat(billing.reserved(campaign)).isEqualTo(1_000);
        assertThat(queue.refreshReduction(b, chatA, 11, 12)).isEmpty();
        var current = queue.refreshReduction(b, chatB, 11, 12).orElseThrow();
        assertThat(current.original()).isEqualTo(1_000);
        assertThat(current.reduced()).isEqualTo(750);
        assertThat(queue.confirmReduction(b, chatB, 11).done()).isFalse();
        assertThat(queue.confirmReduction(b, chatB, 12).done()).isTrue();
        assertThat(queue.confirmReduction(b, chatB, 12).done()).isFalse();
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
        assertThat(longColumn("select sum(brand_bonus_kopecks) from application where campaign_id=?", campaign))
                .isEqualTo(500);
        assertThat(billing.reserved(campaign)).isZero();
    }

    private long chatId() {
        return ThreadLocalRandom.current().nextLong(1_000_000L, Long.MAX_VALUE);
    }

    private long assign(UUID work, long chat) {
        long manager = longColumn("""
                insert into moderator(username,telegram_id,chat_id) values (?,?,?) returning id
                """, "qa_" + UUID.randomUUID(), chat, chat);
        return longColumn("""
                insert into moderation_assignment(application_id,application_public_id,moderator_id,status,
                    chat_id,assigned_at,expires_at)
                select id,public_id,?,'ACTIVE',?,now(),now()+interval '30 minutes' from application where id=?
                returning id
                """, manager, chat, work);
    }

    /** Только внешняя площадка заменена заранее зарегистрированной ссылкой. */
    private UUID submit(UUID campaignId, Actor actor, long views, long bonus, Duration age) {
        return submit(campaignId, actor, views, bonus, age, true, false);
    }

    private UUID submit(UUID campaignId, Actor actor, long views, long bonus, Duration age,
                        boolean verified, boolean shiftReview) {
        return tx.execute(ignored -> {
            Campaign campaign = campaigns.getByIdForUpdate(campaignId).orElseThrow();
            User creator = entities.find(User.class, actor.id());
            billing.requireBudget(campaign, actor.id(), 1_000, 2, bonus);
            UUID character = UUID.randomUUID(), video = UUID.randomUUID(), profile = UUID.randomUUID();
            UUID task = UUID.randomUUID();
            String url = shortsUrl();
            Platform platform = Platform.YOUTUBE_SHORTS;
            Instant published = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            jdbc.update("""
                    insert into brand_character(id,campaign_id,name,bio,instructions,examples,avatars,enabled)
                    values(?,?,?,'','','','',true)
                    """, character, campaignId, character.toString());
            jdbc.update("""
                    insert into brand_video(id,campaign_id,character_id,title,file_key,fingerprint,upload_key)
                    values(?,?,?,'Видео',?,?,?)
                    """, video, campaignId, character, video.toString(), video.toString(), "fixture/"+video);
            jdbc.update("""
                    insert into brand_profile(id,creator_id,character_id,account_id,platform,external_id,username)
                    values(?,?,?,?,?,?,'creator')
                    """, profile, actor.id(), character, UUID.randomUUID(), platform.name(), profile.toString());
            jdbc.update("""
                    insert into social_account(id,user_id,platform,external_id,status,link_method)
                    select account_id,creator_id,platform,external_id,'ACTIVE','SCRAPE' from brand_profile where id=?
                    """,profile);
            jdbc.update("""
                    insert into brand_task(id,campaign_id,creator_id,video_id,status,rate,cap,bonus,goal,delay,created_at,expires_at)
                    values(?,?,?,?,'PUBLISHED',401,1000,?,2,0,now(),now()+interval '24 hours')
                    """, task, campaignId, actor.id(), video, bonus);
            jdbc.update("insert into brand_slot(task_id,video_id,platform,profile_id,slot) values(?,?,?,?,1)",
                    task, video, platform.name(), profile);
            jdbc.update("insert into brand_post(task_id,platform,url,video_key,published_at) values(?,?,?,?,?)",
                    task, platform.name(), url, VideoUrls.videoKey(platform, url), Timestamp.from(published));
            if (!verified) jdbc.update("update brand_post set verified=false where task_id=?", task);
            if (shiftReview) jdbc.update("""
                    update brand_task set status='REVIEW', captured_at=?, selected_platform=? where id=?
                    """, Timestamp.from(published.plus(age).minusSeconds(1)), platform.name(), task);
            Application work = billing.submit(campaign, creator, task, url, platform, published, views,
                    published.plus(age),new ru.trafficmarkering.service.scrape.ScrapeVideo(
                            profile.toString(),"creator",views,views/12,views/90,views/100,views/80,published));
            entities.flush();
            jdbc.update("update brand_task set status='SUBMITTED', application_id=? where id=?", work.getId(), task);
            return work.getId();
        });
    }
}
