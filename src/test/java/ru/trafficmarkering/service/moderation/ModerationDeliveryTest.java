package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.service.moderation.ModerationQueue.Claim;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.RichDelivery;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.RichVideo;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;

import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Никаких реальных файлов, загрузок или отправок. Ожидание ограничено только на случай ошибки в тесте. */
@Timeout(15)
class ModerationDeliveryTest {
    private static final String VIDEO_URL = "https://example.invalid/video";
    private static final String PUBLIC_VIDEO = "https://www.tiktok.com/@demo/video/112233445566778899";
    private static final ModerationVideoFetcher.Candidate KEY = new ModerationVideoFetcher.Candidate("DEMO", PUBLIC_VIDEO);
    private static final String RECORDING_URL = "https://example.invalid/recording";
    private static final Path VIDEO = Path.of("video.mp4");
    private static final Path RECORDING = Path.of("recording.mp4");
    private static final RichDelivery ACCEPTED = new RichDelivery(50L, "video-id", "stats-id");
    private static final Executor NO_BACKGROUND_WORK = task -> { throw new AssertionError("Unexpected preparation"); };
    private final TelegramClient client = mock(TelegramClient.class);
    private final ModerationVideoFetcher fetcher = mock(ModerationVideoFetcher.class);
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelled = new AtomicBoolean();

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    private ModerationDelivery delivery(String videoId, String recordingId, Executor executor) {
        return delivery(videoId, recordingId, executor, VIDEO_URL, false);
    }

    private ModerationDelivery delivery(String videoId, String recordingId, Executor executor, String url, boolean trial) {
        return new ModerationDelivery(client, fetcher, claim(videoId, recordingId, url, trial),
                Duration.ofMinutes(30), cancelled::get, executor);
    }

    private Claim claim(String videoId, String recordingId, String url, boolean trial) {
        var card = new ModerationCard.Data("DEMO", "Демо", null, "Пример", "TikTok", url,
                null, null, null, 0, "stats.mp4", null, 0, false, null, trial, 0, "");
        return new Claim(10L, 20L, ZoneOffset.UTC, card, Platform.TIKTOK,
                url, videoId, RECORDING_URL, recordingId);
    }

    private ModerationFastCard fast(String stats, String url, Executor loader) {
        return new ModerationFastCard(claim(null, stats, url, false), client, fetcher, loader, id -> true, Duration.ZERO);
    }

    @Test
    void saturatedDownloadPoolTakesReadyClipWithoutStartingAnotherDownload() {
        var fast = fast("s", PUBLIC_VIDEO, command -> { throw new RejectedExecutionException(); });
        when(fetcher.takeReady(KEY)).thenReturn(Optional.of(VIDEO));
        when(client.sendReview(eq(20L), eq(new RichVideo(null, VIDEO)), eq(new RichVideo("s", null)),
                anyString(), any())).thenReturn(ACCEPTED);
        var sent = delivery(null, "s", NO_BACKGROUND_WORK, PUBLIC_VIDEO, false).send(fast);
        assertThat(sent.media()).isEqualTo(ModerationCard.Media.BOTH);
        assertThat(fast.pending()).isFalse();
        verify(fetcher).takeReady(KEY);
        verify(fetcher).cleanup(VIDEO);
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    void clipReadyDuringFirstSendNeverEditsInlineAndExpiredStatsIdIsReplacedOnce() {
        var worker = new AtomicReference<Runnable>();
        var upload = new AtomicReference<Runnable>();
        var released = new AtomicBoolean();
        var stored = new AtomicReference<ModerationDelivery.Sent>();
        var fast = fast("old", VIDEO_URL, worker::set);
        when(fetcher.fetchCurrentTikTok(eq(VIDEO_URL), any())).thenReturn(Optional.of(VIDEO));
        when(client.sendReviewStats(eq(20L), eq(new RichVideo("old", null)), anyString(), any()))
                .thenThrow(new TelegramException(400, "old file"));
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenReturn(Optional.of(RECORDING));
        when(client.sendReviewStats(eq(20L), eq(new RichVideo(null, RECORDING)), anyString(), any()))
                .thenAnswer(call -> {
                    worker.get().run();
                    return new RichDelivery(50L, null, "fresh");
                });
        when(client.updateReview(eq(20L), eq(50L), eq(new RichVideo(null, VIDEO)), eq(new RichVideo("fresh", null)),
                anyString(), any())).thenReturn(ACCEPTED);

        var sent = delivery(null, "old", NO_BACKGROUND_WORK).send(fast);
        fast.finish(sent, upload::set, saved -> { stored.set(saved); return true; },
                ignored -> { throw new AssertionError(); }, () -> released.set(true));
        assertThat(sent.recordingId()).isEqualTo("fresh");
        assertThat(upload.get()).isNotNull();
        assertThat(stored.get()).isNull();
        assertThat(released).isFalse();
        upload.get().run();
        assertThat(stored.get().messageId()).isEqualTo(50L);
        assertThat(stored.get().media()).isEqualTo(ModerationCard.Media.BOTH);
        assertThat(released).isTrue();
        verify(fetcher).download(RECORDING_URL, "DEMO-stats.mp4");
        verify(fetcher).cleanup(RECORDING);
        verify(fetcher).cleanup(VIDEO);
    }

    @Test
    void rejectedUploadReleasesTheFileAndKeepsTheOriginalMessage() {
        var worker = new AtomicReference<Runnable>();
        var released = new AtomicBoolean();
        var fast = fast("s", VIDEO_URL, worker::set);
        when(fetcher.fetchCurrentTikTok(eq(VIDEO_URL), any())).thenReturn(Optional.of(VIDEO));
        when(client.sendReviewStats(eq(20L), any(), anyString(), any())).thenReturn(new RichDelivery(50L, null, "s"));
        var sent = delivery(null, "s", NO_BACKGROUND_WORK).send(fast);
        fast.finish(sent, command -> { throw new RejectedExecutionException(); }, saved -> false,
                ignored -> { throw new AssertionError(); }, () -> released.set(true));
        worker.get().run();
        assertThat(released).isTrue();
        verify(fetcher).cleanup(VIDEO);
        verify(client).sendReviewStats(eq(20L), any(), anyString(), any());
        verifyNoMoreInteractions(client);
    }

    @Test
    void ambiguousEarlySendNeverRetriesTheRecordingOrSendsAnotherCard() {
        var worker = new AtomicReference<Runnable>();
        var fast = fast("s", VIDEO_URL, worker::set);
        when(client.sendReviewStats(eq(20L), any(), anyString(), any())).thenThrow(new TelegramException(0, "timeout"));
        assertThatThrownBy(() -> delivery(null, "s", NO_BACKGROUND_WORK).send(fast))
                .isInstanceOf(TelegramException.class);
        verify(client).sendReviewStats(eq(20L), any(), anyString(), any());
        verifyNoMoreInteractions(client);
        verifyNoInteractions(fetcher);
        fast.finish(null, NO_BACKGROUND_WORK, saved -> false, ignored -> {}, () -> {});
        worker.get().run();
    }

    @Test
    void preparedPublicVideoJoinsTheRecordingWithoutAnotherDownload() {
        when(fetcher.prepared(KEY)).thenReturn(Optional.of(Optional.of(VIDEO)));
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenReturn(Optional.of(RECORDING));
        when(client.sendReview(eq(20L), eq(new RichVideo(null, VIDEO)), eq(new RichVideo(null, RECORDING)),
                anyString(), any())).thenReturn(ACCEPTED);
        assertThat(delivery(null, null, pool, PUBLIC_VIDEO, false).send().media()).isEqualTo(ModerationCard.Media.BOTH);
        verify(fetcher).prepared(KEY);
        verify(fetcher).download(RECORDING_URL, "DEMO-stats.mp4");
        verify(fetcher).cleanup(VIDEO);
        verify(fetcher).cleanup(RECORDING);
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    void failedPreparationAllowsOneFallbackOnlyAfterClaim() {
        when(fetcher.prepared(KEY)).thenReturn(Optional.of(Optional.empty()));
        when(fetcher.afterPreparationFailed(KEY)).thenReturn(Optional.of(VIDEO));
        when(client.sendReview(eq(20L), eq(new RichVideo(null, VIDEO)), eq(new RichVideo("s", null)),
                anyString(), any())).thenReturn(ACCEPTED);
        assertThat(delivery(null, "s", NO_BACKGROUND_WORK, PUBLIC_VIDEO, false).send().messageId()).isEqualTo(50L);
        verify(fetcher).prepared(KEY);
        verify(fetcher).afterPreparationFailed(KEY);
        verify(fetcher).cleanup(VIDEO);
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    void withdrawalWhileWaitingPreventsProviderCallAndTelegram() {
        when(fetcher.prepared(KEY)).thenAnswer(call -> {
            cancelled.set(true);
            return Optional.of(Optional.empty());
        });
        assertThat(delivery(null, "s", NO_BACKGROUND_WORK, PUBLIC_VIDEO, false).send()).isNull();
        verify(fetcher).prepared(KEY);
        verifyNoMoreInteractions(fetcher);
        verifyNoInteractions(client);
    }

    @Test
    void trialNeverConsumesARealPreparation() {
        when(fetcher.fetch(Platform.TIKTOK, PUBLIC_VIDEO)).thenReturn(Optional.of(VIDEO));
        when(client.sendReview(eq(20L), eq(new RichVideo(null, VIDEO)), eq(new RichVideo("s", null)),
                anyString(), any())).thenReturn(ACCEPTED);
        assertThat(delivery(null, "s", NO_BACKGROUND_WORK, PUBLIC_VIDEO, true).send().messageId()).isEqualTo(50L);
        verify(fetcher).fetch(Platform.TIKTOK, PUBLIC_VIDEO);
        verify(fetcher).cleanup(VIDEO);
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    void onlyDirectPublicTikTokVideosAreCandidates() {
        assertThat(KEY.eligible()).isTrue();
        assertThat(new ModerationVideoFetcher.Candidate("A", PUBLIC_VIDEO + "?ref=demo").eligible()).isTrue();
        assertThat(new ModerationVideoFetcher.Candidate("A", VIDEO_URL).eligible()).isFalse();
        assertThat(new ModerationVideoFetcher.Candidate("A", "https://www.tiktok.com/@demo").eligible()).isFalse();
        assertThat(new ModerationVideoFetcher.Candidate("", PUBLIC_VIDEO).eligible()).isFalse();
    }

    private void bothFilesAvailable() {
        when(fetcher.fetch(Platform.TIKTOK, VIDEO_URL)).thenReturn(Optional.of(VIDEO));
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenReturn(Optional.of(RECORDING));
    }

    private void verifyBothPreparedOnceAndCleaned() {
        verify(fetcher).fetch(Platform.TIKTOK, VIDEO_URL);
        verify(fetcher).download(RECORDING_URL, "DEMO-stats.mp4");
        verify(fetcher).cleanup(VIDEO);
        verify(fetcher).cleanup(RECORDING);
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    void preparationsOverlapWithoutChangingTheOrderOfAttachmentsOrSendingTwice() {
        var started = new CountDownLatch(2);
        when(fetcher.fetch(Platform.TIKTOK, VIDEO_URL)).thenAnswer(invocation -> {
            started.countDown();
            assertThat(started.await(5, TimeUnit.SECONDS)).as("запись начала скачиваться до конца ролика").isTrue();
            return Optional.of(VIDEO);
        });
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenAnswer(invocation -> {
            started.countDown();
            assertThat(started.await(5, TimeUnit.SECONDS)).as("ролик не ждёт окончания записи").isTrue();
            return Optional.of(RECORDING);
        });
        var video = new RichVideo(null, VIDEO);
        var recording = new RichVideo(null, RECORDING);
        when(client.sendReview(eq(20L), eq(video), eq(recording), anyString(), any())).thenReturn(ACCEPTED);

        var sent = delivery(null, null, pool).send();

        assertThat(sent.media()).isEqualTo(ModerationCard.Media.BOTH);
        assertThat(sent.videoId()).isEqualTo("video-id");
        assertThat(sent.recordingId()).isEqualTo("stats-id");
        verify(client).sendReview(eq(20L), eq(video), eq(recording), anyString(), any());
        verifyNoMoreInteractions(client);
        verifyBothPreparedOnceAndCleaned();
    }

    @Test
    void cachedPairDoesNotStartAnyPreparation() {
        when(client.sendReview(eq(20L), eq(new RichVideo("v", null)), eq(new RichVideo("s", null)),
                anyString(), any())).thenReturn(ACCEPTED);
        assertThat(delivery("v", "s", NO_BACKGROUND_WORK).send().messageId()).isEqualTo(50L);
        verifyNoInteractions(fetcher);
    }

    @Test
    void unavailableRecordingUsesLinkWithoutASecondDownload() {
        when(fetcher.fetch(Platform.TIKTOK, VIDEO_URL)).thenReturn(Optional.of(VIDEO));
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenReturn(Optional.empty());
        when(client.sendVideo(eq(20L), eq(VIDEO), eq("DEMO.mp4"), contains(RECORDING_URL), any(), isNull()))
                .thenReturn(JsonNodeFactory.instance.objectNode().put("message_id", 50));
        assertThat(delivery(null, null, pool).send().media()).isEqualTo(ModerationCard.Media.VIDEO);
        verify(client).sendVideo(eq(20L), eq(VIDEO), eq("DEMO.mp4"), contains(RECORDING_URL), any(), isNull());
        verify(fetcher).fetch(Platform.TIKTOK, VIDEO_URL);
        verify(fetcher).download(RECORDING_URL, "DEMO-stats.mp4");
        verify(fetcher).cleanup(VIDEO);
        verifyNoMoreInteractions(client, fetcher);
    }

    @Test
    void busyPoolUsesTheOriginalSequentialPathOnce() {
        bothFilesAvailable();
        when(client.sendReview(eq(20L), any(), any(), anyString(), any())).thenReturn(ACCEPTED);
        Executor busy = command -> { throw new RejectedExecutionException(); };

        assertThat(delivery(null, null, busy).send().messageId()).isEqualTo(50L);

        var order = inOrder(fetcher, client);
        order.verify(fetcher).fetch(Platform.TIKTOK, VIDEO_URL);
        order.verify(fetcher).download(RECORDING_URL, "DEMO-stats.mp4");
        order.verify(client).sendReview(eq(20L), any(), any(), anyString(), any());
        verifyBothPreparedOnceAndCleaned();
    }

    @Test
    void cancelledAssignmentStartsNothing() {
        cancelled.set(true);
        assertThat(delivery(null, null, NO_BACKGROUND_WORK).send()).isNull();
        verifyNoInteractions(client, fetcher);
    }

    @Test
    void cancellationDuringRecordingSkipsDeliveryAndCleansBothFiles() {
        when(fetcher.fetch(Platform.TIKTOK, VIDEO_URL)).thenReturn(Optional.of(VIDEO));
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenAnswer(invocation -> {
            cancelled.set(true);
            return Optional.of(RECORDING);
        });
        assertThat(delivery(null, null, pool).send()).isNull();
        verifyNoInteractions(client);
        verifyBothPreparedOnceAndCleaned();
    }

    @Test
    void videoErrorStillCollectsAndCleansTheRecording() {
        var failedVideo = new CountDownLatch(1);
        when(fetcher.fetch(Platform.TIKTOK, VIDEO_URL)).thenAnswer(invocation -> {
            failedVideo.countDown();
            throw new IllegalStateException();
        });
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenAnswer(invocation -> {
            assertThat(failedVideo.await(5, TimeUnit.SECONDS)).isTrue();
            return Optional.of(RECORDING);
        });
        assertThatThrownBy(() -> delivery(null, null, pool).send()).isInstanceOf(IllegalStateException.class);
        verify(fetcher).cleanup(RECORDING);
        verifyNoInteractions(client);
    }

    @Test
    void recordingErrorDoesNotOrphanTheVideo() {
        when(fetcher.fetch(Platform.TIKTOK, VIDEO_URL)).thenReturn(Optional.of(VIDEO));
        when(fetcher.download(RECORDING_URL, "DEMO-stats.mp4")).thenThrow(new IllegalStateException());
        assertThatThrownBy(() -> delivery(null, null, pool).send()).hasRootCauseInstanceOf(IllegalStateException.class);
        verify(fetcher).cleanup(VIDEO);
        verifyNoInteractions(client);
    }

    @Test
    void uncertainTelegramResultDoesNotStartAnotherDeliveryOrDownload() {
        bothFilesAvailable();
        when(client.sendReview(eq(20L), any(), any(), anyString(), any())).thenThrow(new TelegramException(0, "timeout"));
        assertThatThrownBy(() -> delivery(null, null, pool).send()).isInstanceOf(TelegramException.class);
        verify(client).sendReview(eq(20L), any(), any(), anyString(), any());
        verifyNoMoreInteractions(client);
        verifyBothPreparedOnceAndCleaned();
    }

    @Test
    void cleanupFailureCannotDiscardAcceptedDeliveryOrSkipSecondCleanup() {
        bothFilesAvailable();
        doThrow(new IllegalStateException()).when(fetcher).cleanup(VIDEO);
        when(client.sendReview(eq(20L), any(), any(), anyString(), any())).thenReturn(ACCEPTED);
        assertThat(delivery(null, null, pool).send().messageId()).isEqualTo(50L);
        verify(client).sendReview(eq(20L), any(), any(), anyString(), any());
        verifyNoMoreInteractions(client);
        verifyBothPreparedOnceAndCleaned();
    }
}
