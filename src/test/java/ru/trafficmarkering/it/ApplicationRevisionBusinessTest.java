package ru.trafficmarkering.it;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.application.ApplicationStatusUpdateRequestDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.service.application.ApplicationService;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.CopyObjectResult;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Реальные миграции, транзакции и HTTP-контракт. Загрузка, копирование и удаление в хранилище подменены. */
class ApplicationRevisionBusinessTest extends CreatorFlowSupport {
    private static final String PUT = "/api/applications/{id}/revision";
    private static final String UPLOAD = PUT + "/presign";
    private static final String QUEUE = "/api/admin/moderation/applications";
    private static final String REASON = "Покажите географию просмотров";
    private static final String ORIGINAL = "stats-recordings/original.mp4";
    @Autowired private ApplicationService applications;
    @Autowired private TransactionTemplate tx;
    @MockBean private S3Client s3;

    @BeforeEach
    void storage() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
                .contentLength(2048L).contentType("video/mp4").eTag("upload").build());
        when(s3.copyObject(any(CopyObjectRequest.class))).thenReturn(CopyObjectResponse.builder()
                .copyObjectResult(CopyObjectResult.builder().eTag("stored").build()).build());
    }

    private Resp presign(Actor creator, UUID id, int round) {
        return postAs(creator.token(), Map.of("filename", "stats.mp4", "contentType", "video/mp4",
                "revisionCount", round), UPLOAD, id);
    }

    private String uploadKey(Actor creator, UUID id, int round) {
        var link = presign(creator, id, round).andExpect(status().isOk()).json();
        assertThat(link.required("uploadUrl").asText()).isNotBlank();
        return link.required("key").asText();
    }

    private Resp submit(Actor creator, UUID id, int round, String key) {
        return putAs(creator.token(), Map.of("statsRecordingKey", key, "revisionCount", round), PUT, id);
    }

    private Map<String, Object> protectedFields(UUID work) {
        return jdbc.queryForMap("""
                select a.id, a.campaign_id, a.creator_id, a.status, a.video_url, a.video_key, a.created_at,
                    a.submitted_at, a.video_published_at, a.views, a.views_synced_at, a.billing_views, a.billing_snapshot_id,
                    a.base_rate_kopecks, a.terms_source, a.terms_min_views, a.terms_max_views,
                    a.terms_max_reward_kopecks, a.link_state, a.promo_state, a.placement_retain_until,
                    a.link_bonus_kopecks, a.promo_bonus_kopecks, a.link_proof_key, a.promo_proof_key,
                    a.accrued_kopecks, a.credited_kopecks, c.budget_kopecks, c.spent_kopecks
                from application a join campaign c on c.id = a.campaign_id where a.id = ?
                """, work);
    }

    @Test
    void requestIsPrivateAndBlocksCustomerModeratorAndBotDecisionsUntilResubmission() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        Actor admin = newStaff(Role.ADMIN);
        UUID campaign = launchCampaign(customer);
        UUID id = submittedApplication(creator, campaign);
        jdbc.update("""
                update application set stats_recording_key = ?, submitted_at = now(), video_published_at = now(),
                    views = 12000, views_synced_at = now(), terms_min_views = 1000, base_rate_kopecks = 4321
                where id = ?
                """, ORIGINAL, id);
        var before = protectedFields(id);
        applications.requestRevision(id, "  " + REASON + "  ");
        var mine = myApplication(creator, id);
        assertThat(mine.required("status").asText()).isEqualTo("PENDING");
        assertThat(mine.required("revisionCount").asInt()).isEqualTo(1);
        assertThat(mine.hasNonNull("revisionRequestedAt")).isTrue();
        assertThat(mine.required("revisionReason").asText()).isEqualTo(REASON);
        var customerView = getAs(customer.token(), "/api/campaigns/{id}/applications", campaign)
                .andExpect(status().isOk()).json().get(0);
        assertThat(customerView.hasNonNull("revisionRequestedAt")).isTrue();
        assertThat(customerView.hasNonNull("revisionReason")).isFalse();
        assertThat(getAs(admin.token(), QUEUE).andExpect(status().isOk()).json().findValuesAsText("id"))
                .doesNotContain(id.toString());
        assertThat(assertThrows(ResponseStatusException.class, () -> applications.requestRevision(id, "Ещё раз"))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        decide(customer, id, "APPROVED", null).andExpect(status().isConflict());
        decide(customer, id, "REJECTED", "Нет").andExpect(status().isConflict());
        decide(customer, id, "COMPLETED", null).andExpect(status().isConflict());
        moderate(admin, id, "APPROVED", null).andExpect(status().isConflict());
        var moderator = Moderator.builder().id(1L).build();
        var decision = new ApplicationStatusUpdateRequestDTO(ApplicationStatus.APPROVED, null);
        assertThat(assertThrows(ResponseStatusException.class, () -> applications.moderateByManager(id, decision, moderator))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(assertThrows(ResponseStatusException.class, () -> applications.approveWithReduction(id, 10, "Причина", moderator))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(protectedFields(id)).isEqualTo(before);
        assertThat(jdbc.queryForList("""
                select payload from task where type = 'NOTIFICATION' and payload like ? and payload like ?
                """, String.class, "%" + creator.email() + "%", "%Обновите запись статистики%"))
                .singleElement().satisfies(text -> assertThat(text).doesNotContain(REASON, ORIGINAL));

        String upload = uploadKey(creator, id, 1);
        var result = submit(creator, id, 1, upload).andExpect(status().isOk()).json();
        assertThat(result.hasNonNull("revisionRequestedAt")).isFalse();
        assertThat(result.hasNonNull("revisionReason")).isFalse();
        assertThat(result.required("revisionCount").asInt()).isEqualTo(1);
        assertThat(result.hasNonNull("fraudScore")).isFalse();
        assertThat(result.get("fraudFlags")).isEmpty();
        assertThat(result.required("statsRecordingUrl").asText()).contains("revision-recordings/").doesNotContain(upload);
        assertThat(protectedFields(id)).isEqualTo(before);
        assertThat(getAs(admin.token(), QUEUE).andExpect(status().isOk()).json().findValuesAsText("id"))
                .contains(id.toString());
        String stored = stringColumn("select stats_recording_key from application where id = ?", id);
        assertThat(jdbc.queryForMap("""
                select previous_recording_key, new_recording_key, reason, submitted_at
                from application_revision where application_id = ? and revision_count = 1
                """, id)).containsEntry("previous_recording_key", ORIGINAL).containsEntry("new_recording_key", stored)
                .containsEntry("reason", REASON).doesNotContainValue(null);
        submit(creator, id, 1, upload).andExpect(status().isConflict());
        verify(s3).copyObject(any(CopyObjectRequest.class));
        var removed = org.mockito.ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3).deleteObject(removed.capture());
        assertThat(removed.getValue().key()).isEqualTo(upload);
        // Прежняя вкладка креатора уже не может изменить файл. Старые вкладки заказчика и
        // администратора не могут одобрить работу на основании прежних доказательств.
        decide(customer, id, "APPROVED", null).andExpect(status().isConflict());
        moderate(admin, id, "REJECTED", "Решение").andExpect(status().isConflict());
        patchAs(admin.token(), Map.of("status", "APPROVED", "revisionCount", 0), QUEUE + "/{id}", id)
                .andExpect(status().isConflict());
        patchAs(admin.token(), Map.of("status", "REJECTED", "reason", "Решение", "revisionCount", 1), QUEUE + "/{id}", id)
                .andExpect(status().isOk());
        assertThat(assertThrows(ResponseStatusException.class, () -> applications.requestRevision(id, REASON))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void onlyOwnerMayUploadAndOnlyTheCurrentRoundMayConsumeAPreparedKey() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(customer);
        UUID id = submittedApplication(creator, campaign);
        UUID other = submittedApplication(creator, campaign);
        presign(creator, id, 1).andExpect(status().isConflict());
        applications.requestRevision(id, REASON);
        applications.requestRevision(other, REASON);
        String firstKey = uploadKey(creator, id, 1);
        for (Actor foreign : new Actor[]{customer, newCreator(), newStaff(Role.ADMIN)}) {
            presign(foreign, id, 1).andExpect(status().isForbidden());
            submit(foreign, id, 1, firstKey).andExpect(status().isForbidden());
        }
        submit(creator, other, 1, firstKey).andExpect(status().isBadRequest());
        submit(creator, id, 1, ORIGINAL).andExpect(status().isBadRequest());
        putAs(creator.token(), Map.of("statsRecordingKey", firstKey), PUT, id).andExpect(status().isBadRequest());
        submit(creator, id, 2, firstKey).andExpect(status().isConflict());
        verify(s3, never()).headObject(any(HeadObjectRequest.class));

        // У старой работы исходной записи могло не быть.
        submit(creator, id, 1, firstKey).andExpect(status().isOk());
        String previous = stringColumn("select stats_recording_key from application where id = ?", id);
        applications.requestRevision(id, "Следующая доработка");
        presign(creator, id, 1).andExpect(status().isConflict());
        submit(creator, id, 1, firstKey).andExpect(status().isConflict());
        submit(creator, id, 2, firstKey).andExpect(status().isBadRequest());
        submit(creator, id, 2, previous).andExpect(status().isBadRequest());
        submit(creator, id, 2, uploadKey(creator, id, 2)).andExpect(status().isOk());
        assertThat(longColumn("select count(*) from application_revision where application_id = ? and submitted_at is not null", id))
                .isEqualTo(2);
        assertThat(stringColumn("select previous_recording_key from application_revision where application_id = ? and revision_count = 2", id))
                .isEqualTo(previous);
    }

    @Test
    void snapshotAndAmountsRemainIdenticalEvenAcrossTwoConcurrentResponses() throws Exception {
        Actor creator = newCreator();
        UUID campaign = launchSnapshotCampaign(fundedCustomer(FUNDS), Map.of());
        UUID id = submittedApplication(creator, campaign);
        Long snapshot = jdbc.queryForObject("""
                insert into application_view_snapshot(application_id, captured_at, views, source)
                values (?, now(), 7200, 'MANUAL') returning id
                """, Long.class, id);
        jdbc.update("""
                update application set stats_recording_key = ?, submitted_at = now(), billing_views = 7200, billing_snapshot_id = ?,
                    views = 9100, base_rate_kopecks = 3200, terms_min_views = 100, terms_max_views = 8000,
                    promo_state = 'PENDING', promo_proof_key = 'placement-proofs/demo.png',
                    terms_max_reward_kopecks = 25000, placement_retain_until = now() + interval '7 days'
                where id = ?
                """, ORIGINAL, snapshot, id);
        var before = protectedFields(id);
        applications.requestRevision(id, REASON);
        String key = uploadKey(creator, id, 1);
        var barrier = new CyclicBarrier(2);
        Callable<Integer> send = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return submit(creator, id, 1, key).status();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(send);
            var two = pool.submit(send);
            assertThat(java.util.List.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        verify(s3).copyObject(any(CopyObjectRequest.class));
        assertThat(protectedFields(id)).isEqualTo(before);
        assertThat(longColumn("select count(*) from application_view_snapshot where application_id = ?", id)).isOne();
        assertThat(longColumn("select count(*) from application_accrual_history where application_id = ?", id)).isZero();
    }

    @Test
    void failedOrRolledBackRequestDoesNotNotifyOrLeaveHistoryAndMissingFileDoesNotReplaceEvidence() {
        Actor creator = newCreator();
        UUID id = takeOffer(creator, launchCampaign(fundedCustomer(FUNDS)));
        assertThat(assertThrows(ResponseStatusException.class, () -> applications.requestRevision(id, REASON))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        putVideo(id, "PENDING");
        jdbc.update("update application set stats_recording_key = ? where id = ?", ORIGINAL, id);
        for (String invalid : new String[]{null, "   ", "а".repeat(301)}) {
            assertThat(assertThrows(ResponseStatusException.class, () -> applications.requestRevision(id, invalid))
                    .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        tx.executeWithoutResult(transaction -> {
            applications.requestRevision(id, REASON);
            transaction.setRollbackOnly();
        });
        assertThat(longColumn("select count(*) from application_revision where application_id = ?", id)).isZero();
        assertThat(longColumn("select count(*) from task where type = 'NOTIFICATION' and payload like ? and payload like ?",
                "%" + creator.email() + "%", "%Обновите запись статистики%")).isZero();
        applications.requestRevision(id, "а".repeat(300));
        when(s3.headObject(any(HeadObjectRequest.class))).thenThrow(S3Exception.builder().statusCode(404).build());
        submit(creator, id, 1, uploadKey(creator, id, 1)).andExpect(status().isBadRequest());
        assertThat(stringColumn("select stats_recording_key from application where id = ?", id)).isEqualTo(ORIGINAL);
        assertThat(myApplication(creator, id).hasNonNull("revisionRequestedAt")).isTrue();
        verify(s3, never()).copyObject(any(CopyObjectRequest.class));
        deleteAs(creator.token(), "/api/applications/{id}", id).andExpect(status().isNoContent());
        assertThat(longColumn("select count(*) from application_revision where application_id = ?", id)).isZero();
    }
}
