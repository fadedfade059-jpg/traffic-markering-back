package ru.trafficmarkering.brand;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.storage.FileStorage;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** The actual V77 row after restore and migration. No replacement seed data after migration.
 * Repository lookups and object transport are fixtures. All proof SQL is the production path. */
public final class LegacyEvidenceFixture {
    private LegacyEvidenceFixture() {}

    public static void exercise(JdbcTemplate db, UUID application) {
        var tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(db.getDataSource())));
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var t=db.queryForMap("select * from brand_task where application_id=?",application);
            UUID job=(UUID)t.get("id"),campaign=(UUID)t.get("campaign_id");
            long creator=(Long)t.get("creator_id");
            long admin=db.queryForObject("""
                    insert into users(username,name,role) values ('reviewer@it.test','Reviewer','ADMIN') returning id
                    """,Long.class);
            var users=mock(UserRepository.class);
            var operator=mock(User.class);
            when(operator.getRole()).thenReturn(Role.ADMIN);
            when(users.findById(admin)).thenReturn(Optional.of(operator));
            var offers=mock(GetterCampaign.class);
            var offer=mock(Campaign.class);
            when(offers.getByIdForUpdate(campaign)).thenReturn(Optional.of(offer));
            var files=mock(FileStorage.class);
            var storage=mock(S3Client.class);
            when(files.presignUpload(anyString(),anyString(),anyString())).thenReturn(
                    new FileStorage.PresignedUpload("https://fixture.invalid/upload","brand-evidence/"+job+"/archive.mp4"));
            when(storage.headObject(any(HeadObjectRequest.class))).thenAnswer(i->HeadObjectResponse.builder()
                    .contentLength(5000L).contentType("video/mp4")
                    .eTag(i.getArgument(0,HeadObjectRequest.class).key().startsWith("brand/")?"BRPENDING":"archived").build());
            when(storage.copyObject(any(CopyObjectRequest.class))).thenAnswer(i->CopyObjectResponse.builder()
                    .copyObjectResult(CopyObjectResult.builder().eTag(i.getArgument(0,CopyObjectRequest.class).copySourceIfMatch()).build()).build());
            var media=new BrandMedia(files,storage,db);
            var legacy=new BrandLegacyProof(db,media,files,storage);
            ReflectionTestUtils.setField(media,"bucket","fixture");
            ReflectionTestUtils.setField(legacy,"bucket","fixture");
            var billing=new BrandBilling(db,null,null,null,null,null,null,null);
            var reviews=new BrandReviews(users,new BrandQueries(db,files,billing),files,null,db,offers,null);
            assertThat(billing.moderationItem(application).proofConfirmed()).isFalse();
            assertThat(billing.moderationItem(application).effectiveProofKey()).isNull();
            assertThat(billing.moderationItem(application).legacyProofRequired()).isTrue();
            media.seal(campaign,(UUID)t.get("video_id"));
            var a=new HashMap<String,Object>();
            a.put("jobId",job.toString());
            a.put("platform","TIKTOK");
            a.put("contentType","video/mp4");
            var upload=legacy.upload(campaign,creator,new BrandInput(a));
            a.put("recordingKey","stats-recordings/legacy.mp4");
            assertThatThrownBy(()->legacy.replace(campaign,creator,new BrandInput(a))).isInstanceOf(IllegalArgumentException.class);
            a.put("recordingKey",upload.get("key"));
            legacy.replace(campaign,creator,new BrandInput(a));
            var pending=billing.moderationItem(application);
            assertThat(pending.proofConfirmed()).isFalse();
            assertThat(pending.effectiveProofKey()).isNotNull().isNotEqualTo("stats-recordings/legacy.mp4");
            a.put("decision","CONFIRM_PROOF");
            a.put("proofVersion",pending.proofVersion().toString());
            a.put("videoKey","BRPENDING");
            a.put("originalSource",true);
            a.put("reason","Сверены исходный архив и видеозапись");
            a.put("observedViews",1500);
            var instant=((java.sql.Timestamp)t.get("captured_at")).toInstant();
            a.put("observedAt",instant.plusSeconds(1).toString());
            assertThatThrownBy(()->reviews.decide(admin,job,new BrandInput(a))).isInstanceOf(IllegalArgumentException.class);
            a.put("observedAt",instant.toString());
            reviews.decide(admin,job,new BrandInput(a));
            assertThatThrownBy(()->reviews.decide(admin,job,new BrandInput(a))).isInstanceOf(IllegalArgumentException.class);
            assertThat(billing.moderationItem(application).proofConfirmed()).isTrue();
            assertThat(db.queryForMap("""
                    select a.stats_recording_key,a.accrued_kopecks,a.credited_kopecks,a.status,m.views,m.captured_at
                    from application a join application_view_snapshot m on m.id=a.billing_snapshot_id where a.id=?
                    """,application)).containsEntry("views",1500L).containsEntry("captured_at",t.get("captured_at"))
                    .containsEntry("stats_recording_key","stats-recordings/legacy.mp4").containsEntry("status","PENDING")
                    .containsEntry("accrued_kopecks",0L).containsEntry("credited_kopecks",0L);
        });
    }
}
