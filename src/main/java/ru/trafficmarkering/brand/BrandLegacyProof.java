package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.service.storage.FileStorage;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static ru.trafficmarkering.brand.BrandInput.*;

/** Attach fresh evidence to an existing manual snapshot, never re-submit or re-price it. */
@Service
@RequiredArgsConstructor
@Transactional(propagation=Propagation.MANDATORY)
class BrandLegacyProof {
    private static final Map<String,String> TYPES=Map.of("video/mp4","mp4","video/quicktime","mov","video/webm","webm");
    private static final String INVALID="Запись не подходит к текущему замеру. Обновите задание и повторите загрузку.";
    private final JdbcTemplate db;
    private final BrandMedia media;
    private final FileStorage storage;
    private final S3Client s3;
    @Value("${s3.bucket}") private String bucket;

    private record Target(UUID task,UUID application,long snapshot,int revision,String platform) {}

    private Target target(UUID campaign,Long creator,BrandInput a) {
        check(!a.data().containsKey("claimedViews"),"Число просмотров уже зафиксировано");
        var job=a.id("jobId");
        String platform=platform(a.required("platform",32)).name();
        // BrandService has already locked this campaign and checked the authenticated actor.
        return db.query("""
                select t.application_id,m.id,t.proof_revision
                from brand_task t join application a on a.id=t.application_id
                join application_view_snapshot m on m.id=a.billing_snapshot_id
                join brand_post p on p.task_id=t.id and p.platform=t.selected_platform
                join brand_current_proof cp on cp.task_id=t.id and cp.application_id=a.id
                    and cp.snapshot_id=m.id and cp.revision=t.proof_revision and cp.needs_replacement
                where t.campaign_id=? and t.creator_id=? and t.id=? and t.selected_platform=?
                and t.status='SUBMITTED' and a.status='PENDING' and m.source='MANUAL'
                for update of t,a,m,p
                """,(rs,n)->new Target(job,rs.getObject(1,UUID.class),rs.getLong(2),rs.getInt(3),platform),
                campaign,creator,job,platform).stream().findFirst().orElseThrow(()->new IllegalArgumentException(INVALID));
    }

    Map<String,Object> upload(UUID campaign,Long creator,BrandInput a) {
        var t=target(campaign,creator,a);
        String type=a.required("contentType",100).toLowerCase(Locale.ROOT);
        check(TYPES.containsKey(type),"Нужна запись MP4, MOV или WebM");
        var upload=storage.presignUpload("proof."+TYPES.get(type),type,"brand-evidence/"+t.task);
        check(db.update("update brand_task set proof_revision=proof_revision+1 where id=? and proof_revision=?",
                t.task,t.revision)==1,INVALID);
        check(db.update("""
                with intent as (
                    insert into brand_recording(upload_key,creator_id,task_id,platform,video_key,captured_at,expires_at,mime)
                    select ?,a.creator_id,a.brand_task_id,a.platform,a.video_key,m.captured_at,
                        clock_timestamp()+interval '30 minutes',?
                    from application a join application_view_snapshot m on m.id=a.billing_snapshot_id
                    where a.id=? and m.id=?
                    returning upload_key
                )
                insert into brand_proof_replacement(upload_key,application_id,snapshot_id,revision,views)
                select intent.upload_key,m.application_id,m.id,?,m.views
                from intent cross join application_view_snapshot m where m.id=?
                """,upload.key(),type,t.application,t.snapshot,t.revision+1,t.snapshot)==1,INVALID);
        return map("key",upload.key(),"uploadUrl",upload.uploadUrl());
    }

    void replace(UUID campaign,Long creator,BrandInput a) {
        var t=target(campaign,creator,a);
        String key=a.required("recordingKey",512);
        var type=db.queryForList("""
                select r.mime from brand_proof_replacement x join brand_recording r on r.upload_key=x.upload_key
                join application a on a.id=x.application_id and a.video_key=r.video_key
                join application_view_snapshot m on m.id=x.snapshot_id and m.captured_at=r.captured_at and m.views=x.views
                where x.application_id=? and x.snapshot_id=? and x.revision=? and x.accepted_at is null
                and r.upload_key=? and r.task_id=? and r.creator_id=? and r.platform=?
                and r.frozen_key is null and r.expires_at>clock_timestamp() for update of r,x
                """,String.class,t.application,t.snapshot,t.revision,key,t.task,creator,t.platform)
                .stream().findFirst().orElseThrow(()->new IllegalArgumentException(INVALID));
        try {
            var head=s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            check(head!=null && head.contentLength()!=null && head.contentLength()>0 && head.contentLength()<=500L*1024*1024
                    && TYPES.containsKey(type) && type.equals(head.contentType()) && head.eTag()!=null && !head.eTag().isBlank(),
                    "Проверьте тип и размер записи");
            String frozen=media.freeze(key,head.eTag()+":"+head.contentLength(),"stats-recordings");
            check(db.update("""
                    update brand_recording set frozen_key=? where upload_key=? and frozen_key is null
                    and expires_at>clock_timestamp()
                    """,frozen,key)==1,INVALID);
            check(db.update("""
                    update brand_proof_replacement set accepted_at=clock_timestamp(),size_bytes=?
                    where upload_key=? and accepted_at is null
                    """,head.contentLength(),key)==1,INVALID);
            db.update("delete from brand_proof_check where application_id=?",t.application);
            check(db.update("update brand_task set proof_issue=null where id=? and proof_revision=?",
                    t.task,t.revision)==1,INVALID);
        } catch (SdkException e) {
            throw new IllegalArgumentException("Запись не загрузилась. Повторите загрузку.");
        }
    }
}
