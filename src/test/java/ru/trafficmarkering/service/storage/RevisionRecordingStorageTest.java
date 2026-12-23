package ru.trafficmarkering.service.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.service.application.impl.StatsRecordings;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.CopyObjectResult;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RevisionRecordingStorageTest {
    private final UUID id = UUID.randomUUID();
    private final String prefix = "revision-uploads/" + id + "/2";
    private final String key = prefix + "/" + UUID.randomUUID() + ".mp4";
    private final FileStorage files = mock(FileStorage.class);
    private final S3Client s3 = mock(S3Client.class);
    private final RevisionRecordingStorage storage = new RevisionRecordingStorage(files, s3, "test");

    @BeforeEach
    void begin() {
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void stop() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    private static void complete(int result) {
        TransactionSynchronizationManager.getSynchronizations().forEach(callback -> callback.afterCompletion(result));
    }

    private void available() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
                .contentType("video/mp4").contentLength(200L * 1024 * 1024).eTag("source-version").build());
        when(s3.copyObject(any(CopyObjectRequest.class))).thenReturn(CopyObjectResponse.builder()
                .copyObjectResult(CopyObjectResult.builder().eTag("copied").build()).build());
    }

    private String deletedKey() {
        var deletion = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3).deleteObject(deletion.capture());
        return deletion.getValue().key();
    }

    @Test
    void onlyStagingReceivesAnUploadUrlAndCommitPreservesTheServerCopy() {
        available();
        when(files.presignUpload("recording.mp4", "video/mp4", prefix))
                .thenReturn(new FileStorage.PresignedUpload("https://example.invalid/put", key));
        assertThat(storage.presign(id, 2, "video/mp4").key()).isEqualTo(key);
        String stored = storage.accept(id, 2, key);
        var copy = ArgumentCaptor.forClass(CopyObjectRequest.class);
        verify(s3).copyObject(copy.capture());
        assertThat(copy.getValue().sourceKey()).isEqualTo(key);
        assertThat(copy.getValue().copySourceIfMatch()).isEqualTo("source-version");
        assertThat(copy.getValue().destinationKey()).isEqualTo(stored);
        assertThat(stored).startsWith("revision-recordings/").endsWith(".mp4");
        assertThrows(ResponseStatusException.class, () -> StatsRecordings.requireKey(key));
        assertThrows(ResponseStatusException.class, () -> StatsRecordings.requireKey(stored));
        verify(s3, never()).deleteObject(any(DeleteObjectRequest.class));
        complete(TransactionSynchronization.STATUS_COMMITTED);
        assertThat(deletedKey()).isEqualTo(key);
    }

    @Test
    void rollbackDiscardsOnlyTheNewCopyAndKeepsTheUploadForRetry() {
        available();
        String stored = storage.accept(id, 2, key);
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertThat(deletedKey()).isEqualTo(stored);
    }

    @Test
    void rejectsAnotherApplicationRoundOrNamespaceBeforeReadingStorage() {
        assertThrows(ResponseStatusException.class, () -> storage.presign(id, 2, "image/png"));
        assertThrows(ResponseStatusException.class, () -> storage.accept(UUID.randomUUID(), 2, key));
        assertThrows(ResponseStatusException.class, () -> storage.accept(id, 1, key));
        assertThrows(ResponseStatusException.class, () -> storage.accept(id, 2, "stats-recordings/old.mp4"));
        verifyNoInteractions(s3, files);
    }

    @Test
    void emptyOversizedMistypedOrUnversionedUploadsAreNeverCopied() {
        for (var metadata : new HeadObjectResponse[] {
                HeadObjectResponse.builder().contentType("video/mp4").contentLength(0L).eTag("v").build(),
                HeadObjectResponse.builder().contentType("video/mp4").contentLength(200L * 1024 * 1024 + 1).eTag("v").build(),
                HeadObjectResponse.builder().contentType("image/png").contentLength(2L).eTag("v").build(),
                HeadObjectResponse.builder().contentType("video/webm").contentLength(2L).eTag("v").build(),
                HeadObjectResponse.builder().contentType("video/mp4").contentLength(2L).build()}) {
            when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(metadata);
            assertThat(assertThrows(ResponseStatusException.class, () -> storage.accept(id, 2, key)).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
        verify(s3, never()).copyObject(any(CopyObjectRequest.class));
    }

    @Test
    void concurrentReplacementOfStagingFileIsAConflictWithoutStorageDetails() {
        available();
        when(s3.copyObject(any(CopyObjectRequest.class))).thenThrow(S3Exception.builder()
                .statusCode(412).message("changed " + key).build());
        var error = assertThrows(ResponseStatusException.class, () -> storage.accept(id, 2, key));
        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.getReason()).doesNotContain(key);
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertThat(deletedKey()).startsWith("revision-recordings/");
    }
}
