package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.trafficmarkering.service.storage.FileStorage;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.core.exception.SdkException;
import java.util.*;
import static ru.trafficmarkering.brand.BrandInput.*;

@Service
@RequiredArgsConstructor
class BrandMedia {
    private static final Map<String,String> TYPES = Map.of("video/mp4","mp4","video/webm","webm",
            "video/quicktime","mov","image/jpeg","jpg","image/png","png","image/webp","webp");
    private final FileStorage storage;
    private final S3Client s3;
    private final JdbcTemplate db;
    @Value("${s3.bucket}") private String bucket;

    Map<String,Object> presign(UUID campaign, BrandInput input) {
        String type = input.required("contentType",100).toLowerCase(Locale.ROOT);
        check(TYPES.containsKey(type),"Поддерживаются MP4, MOV, WebM, JPG, PNG и WebP");
        var upload = storage.presignUpload("media."+TYPES.get(type),type,"brand/"+campaign);
        return map("uploadUrl",upload.uploadUrl(),"key",upload.key());
    }

    String verify(UUID campaign, String key, boolean video) {
        check(key.matches("brand/"+campaign+"/[a-f0-9-]{36}\\.[a-z0-9]+"), "Загрузите файл в этот оффер");
        try {
            var head = s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            String type = head.contentType();
            check(type!=null && TYPES.containsKey(type) && key.endsWith("."+TYPES.get(type))
                    && type.startsWith(video?"video/":"image/"),"Проверьте тип файла");
            check(head.contentLength()>0 && head.contentLength() <= (video?500L:10L)*1024*1024,
                    video?"Размер ролика от 1 байта до 500 МБ":"Размер аватарки до 10 МБ");
            check(head.eTag()!=null,"Не удалось проверить файл");
            return head.eTag()+":"+head.contentLength();
        } catch (SdkException e) {
            if (e instanceof software.amazon.awssdk.services.s3.model.S3Exception error && error.statusCode()==404)
                throw new IllegalArgumentException("Файл не найден в хранилище. Повторите загрузку.");
            throw new IllegalArgumentException("Хранилище недоступно. Повторите сохранение позже.");
        }
    }


    void seal(UUID campaign,UUID video) {
        var rows=db.queryForList("""
                select file_key,fingerprint,upload_key,legacy_copy from brand_video where id=? and campaign_id=? for update
                """,video,campaign);
        check(!rows.isEmpty(),"Ролик недоступен");
        var row=rows.getFirst();
        if (row.get("upload_key")!=null || row.get("legacy_copy")!=null) return;
        String source=(String)row.get("file_key");
        String expected=(String)row.get("fingerprint");
        check(expected.equals(verify(campaign,source,true)),"Содержимое отличается от принятого файла. Требуется ручной разбор");
        var frozen=freeze(source,expected,"brand/"+campaign+"/originals");
        db.update("""
                update brand_video set legacy_copy=?,preview_key=null,preview_due=now(),preview_attempts=0,preview_retried=false
                where id=? and campaign_id=? and legacy_copy is null and upload_key is null
                """,frozen,video,campaign);
    }

    // The PUT URL can still be valid for 30 minutes. Never distribute that mutable object.
    String freeze(String source,String fingerprint,String prefix) {
        String dest=prefix+"/"+UUID.randomUUID()+source.substring(source.lastIndexOf('.'));
        String tag=fingerprint.substring(0,fingerprint.lastIndexOf(':'));
        try {
            var copy=s3.copyObject(CopyObjectRequest.builder().sourceBucket(bucket).sourceKey(source)
                    .copySourceIfMatch(tag).destinationBucket(bucket).destinationKey(dest).build());
            check(copy!=null && copy.copyObjectResult()!=null && tag.equals(copy.copyObjectResult().eTag()),
                    "Не удалось подтвердить копию файла");
            return dest;
        } catch (SdkException e) {
            throw new IllegalArgumentException("Файл изменился или хранилище недоступно. Повторите загрузку.");
        }
    }

    Map<String,Object> recording(UUID job, Long uid, String platform, BrandInput a) {
        String type=a.required("contentType",100).toLowerCase(Locale.ROOT);
        check(TYPES.containsKey(type) && type.startsWith("video/"),"Нужна запись MP4, MOV или WebM");
        var upload=storage.presignUpload("proof."+TYPES.get(type),type,"brand-evidence/"+job);
        check(db.update("""
                insert into brand_recording(upload_key,creator_id,task_id,platform,video_key,captured_at,expires_at,mime)
                select ?,t.creator_id,t.id,p.platform,p.video_key,t.captured_at,clock_timestamp()+interval '30 minutes',?
                from brand_task t join brand_post p on p.task_id=t.id and p.platform=t.selected_platform
                where t.id=? and t.creator_id=? and t.status='REVIEW' and t.eligibility_hold is null and p.platform=? and p.verified
                """,upload.key(),type,job,uid,platform)==1,"Заявка на разбор не найдена");
        return map("uploadUrl",upload.uploadUrl(),"key",upload.key());
    }

    String verifyRecording(String key,UUID job,Long uid,String platform) {
        var valid=db.queryForList("""
                select r.mime from brand_recording r join brand_task t on t.id=r.task_id
                join brand_post p on p.task_id=t.id and p.platform=t.selected_platform
                where r.upload_key=? and r.task_id=? and r.creator_id=? and r.platform=?
                and r.creator_id=t.creator_id and r.platform=p.platform and r.video_key=p.video_key
                and r.captured_at=t.captured_at and r.expires_at>clock_timestamp() and r.frozen_key is null
                and t.status='REVIEW' and t.eligibility_hold is null and p.verified for update of r
                """,String.class,key,job,uid,platform);
        check(!valid.isEmpty(),"Загрузите свою запись для этой публикации заново");
        try {
            var head=s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            check(head.contentLength()>0 && head.contentLength()<=500L*1024*1024 &&
                    valid.getFirst().equals(head.contentType()) && head.eTag()!=null,"Проверьте тип и размер записи");
            String dest=freeze(key,head.eTag()+":"+head.contentLength(),"stats-recordings");
            db.update("update brand_recording set frozen_key=? where upload_key=?",dest,key);
            return dest;
        } catch (SdkException e) {
            throw new IllegalArgumentException("Запись не загрузилась. Повторите загрузку.");
        }
    }
}
