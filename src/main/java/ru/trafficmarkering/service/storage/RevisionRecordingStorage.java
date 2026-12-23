package ru.trafficmarkering.service.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.file.PresignUploadResponseDTO;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Обычный путь stats-recordings/ не принимает ни временные, ни окончательные файлы доработок. */
@Component
@Slf4j
public class RevisionRecordingStorage {
    private static final long MAX_BYTES = 200L * 1024 * 1024;
    private static final Map<String, String> EXTENSIONS = Map.of(
            "video/mp4", ".mp4", "video/quicktime", ".mov", "video/webm", ".webm");
    private static final Pattern NAME = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}[.](mp4|mov|webm)");

    private final FileStorage storage;
    private final S3Client s3;
    private final String bucket;

    public RevisionRecordingStorage(FileStorage storage, S3Client s3, @Value("${s3.bucket}") String bucket) {
        this.storage = storage;
        this.s3 = s3;
        this.bucket = bucket;
    }

    private static String prefix(UUID id, int round) {
        return "revision-uploads/" + id + "/" + round;
    }

    public PresignUploadResponseDTO presign(UUID id, int round, String type) {
        String mime = type.toLowerCase(Locale.ROOT);
        String extension = EXTENSIONS.get(mime);
        if (extension == null) throw invalidFile();
        var upload = storage.presignUpload("recording" + extension, mime, prefix(id, round));
        return new PresignUploadResponseDTO(upload.uploadUrl(), upload.key());
    }

    /** Вызывается после проверки владельца под блокировкой заявки. Клиенту никогда не выдаётся PUT на копию. */
    public String accept(UUID id, int round, String key) {
        String expected = prefix(id, round) + "/";
        if (key == null || !key.startsWith(expected) || !NAME.matcher(key.substring(expected.length())).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Загрузите новую запись для этой доработки");
        }
        try {
            var head = s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key)
                    .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(8))).build());
            String extension = head.contentType() == null ? null : EXTENSIONS.get(head.contentType().toLowerCase(Locale.ROOT));
            if (extension == null || !key.endsWith(extension) || head.contentLength() == null
                    || head.contentLength() <= 0 || head.contentLength() > MAX_BYTES
                    || head.eTag() == null || head.eTag().isBlank()) {
                throw invalidFile();
            }
            String stored = "revision-recordings/" + UUID.randomUUID() + extension;
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_COMMITTED) discard(key);
                    if (status == STATUS_ROLLED_BACK) discard(stored);
                }
            });
            // Если креатор заменил временный файл между HEAD и COPY, старую проверку использовать нельзя.
            var copy = s3.copyObject(CopyObjectRequest.builder()
                    .sourceBucket(bucket).sourceKey(key).copySourceIfMatch(head.eTag())
                    .destinationBucket(bucket).destinationKey(stored)
                    .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(20))).build());
            if (copy.copyObjectResult() == null || copy.copyObjectResult().eTag() == null) {
                throw unavailable();
            }
            return stored;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) throw invalidFile();
            if (e.statusCode() == 412) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Файл изменился. Загрузите запись заново");
            }
            throw unavailable();
        } catch (SdkException e) {
            throw unavailable();
        }
    }

    private void discard(String key) {
        try {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key)
                    .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(5))).build());
        } catch (RuntimeException e) {
            log.warn("Доработка: не удалось удалить неиспользуемую копию записи");
        }
    }

    private static ResponseStatusException invalidFile() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Загрузите запись статистики в MP4, MOV или WebM до 200 МБ");
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Не удалось сохранить запись. Повторите позже");
    }
}
