package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.trafficmarkering.service.storage.FileStorage;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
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
            throw new IllegalArgumentException("Файл не найден в хранилище. Повторите загрузку.");
        }
    }

    void verifyRecording(String key) {
        check(key.matches("stats-recordings/[a-f0-9-]{36}\\.[a-zA-Z0-9]{1,10}"),"Приложите запись статистики");
        try {
            var head=s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            check(head.contentLength()>0 && head.contentType()!=null && head.contentType().startsWith("video/"),
                    "Нужна видеозапись статистики");
        } catch (SdkException e) {
            throw new IllegalArgumentException("Запись не загрузилась. Повторите загрузку.");
        }
    }
}
