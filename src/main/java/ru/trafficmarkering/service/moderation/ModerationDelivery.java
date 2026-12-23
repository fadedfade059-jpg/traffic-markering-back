package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.moderation.ModerationAssignment;
import ru.trafficmarkering.service.moderation.ModerationCard.Media;
import ru.trafficmarkering.service.moderation.ModerationQueue.Claim;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.RichVideo;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Одна карточка на заявку. Резервный формат пробуем только после однозначного отказа Telegram. */
@Slf4j
final class ModerationDelivery {

    record Sent(long messageId, Media media, String videoId, String recordingId, Instant deadline) {
        static Sent from(ModerationAssignment assignment) {
            Long id = assignment.getMessageId();
            if (id == null) {
                return null;
            }
            boolean recording = id.equals(assignment.getStatsMessageId());
            Media media = Boolean.TRUE.equals(assignment.getWithVideo())
                    ? (recording ? Media.BOTH : Media.VIDEO)
                    : (recording ? Media.RECORDING : Media.LINKS);
            return new Sent(id, media, assignment.getVideoFileId(), assignment.getStatsFileId(), assignment.getExpiresAt());
        }

        void store(ModerationAssignment assignment) {
            assignment.setMessageId(messageId);
            assignment.setWithVideo(media.hasVideo());
            assignment.setVideoFileId(videoId);
            assignment.setStatsMessageId(media.hasRecording() ? messageId : null);
            assignment.setStatsFileId(recordingId);
            assignment.setExpiresAt(deadline);
        }
    }

    private final TelegramClient client;
    private final ModerationVideoFetcher fetcher;
    private final Claim claim;
    private final Duration hold;
    private final BooleanSupplier cancelled;
    private final Executor recordings;
    private final Object keyboard;
    private final List<Path> temporary = new ArrayList<>(2);
    private long videoNanos;
    private long recordingNanos;
    private long telegramNanos;

    ModerationDelivery(TelegramClient client, ModerationVideoFetcher fetcher, Claim claim, Duration hold,
                       BooleanSupplier cancelled, Executor recordings) {
        this.client = client;
        this.fetcher = fetcher;
        this.claim = claim;
        this.hold = hold;
        this.cancelled = cancelled;
        this.recordings = recordings;
        this.keyboard = ModerationCard.decisionKeyboard(claim.assignmentId(), claim.card().trial());
    }

    Sent send() {
        return send(null);
    }

    Sent send(ModerationFastCard fast) {
        long start = System.nanoTime();
        boolean parallel = false;
        try {
            if (stopped()) {
                return null;
            }
            var pendingRecording = startRecording();
            parallel = pendingRecording != null;
            RichVideo video;
            RichVideo recording = null;
            try {
                if (fast == null) {
                    video = load(Media.VIDEO, claim.fileId());
                } else {
                    long wait = System.nanoTime();
                    video = remember(fast.firstResult());
                    videoNanos += System.nanoTime() - wait;
                }
            } finally {
                // Даже при ошибке ролика дожидаемся записи. Отмена Future могла бы потерять
                // уже скачанный файл. Список для уборки меняет только поток отправителя.
                if (pendingRecording != null) {
                    recording = remember(pendingRecording.join());
                }
            }
            if (stopped()) {
                return null;
            }
            if (pendingRecording == null) {
                recording = load(Media.RECORDING, claim.statsFileId());
            }
            if (fast != null && fast.pending()) {
                if (stopped()) {
                    return null;
                }
                if (fast.ready()) {
                    video = remember(fast.consume());
                } else {
                    return early(recording);
                }
            }
            for (int attempt = 0; video != null && recording != null; attempt++) {
                try {
                    return pair(video, recording);
                } catch (TelegramException e) {
                    checkRejection(e);
                    if (attempt > 0 || e.getCode() != 400 || stopped()) {
                        break;
                    }
                    // Telegram не уточняет, какой file_id устарел. Если источник недоступен,
                    // второй файл всё ещё можно отправить в паре с его сохранённым file_id.
                    RichVideo newVideo = video.fileId() == null ? null : load(Media.VIDEO, null);
                    if (stopped()) {
                        return null;
                    }
                    RichVideo newRecording = recording.fileId() == null ? null : load(Media.RECORDING, null);
                    if (newVideo == null && newRecording == null) {
                        break;
                    }
                    if (newVideo != null) {
                        video = newVideo;
                    }
                    if (newRecording != null) {
                        recording = newRecording;
                    }
                }
            }

            Sent sent = single(video, Media.VIDEO);
            if (sent == null) {
                sent = single(recording, Media.RECORDING);
            }
            if (sent != null || stopped()) {
                return sent;
            }
            Instant deadline = Instant.now().plus(hold);
            JsonNode text = telegram(() -> client.sendMessage(claim.chatId(), caption(Media.LINKS, deadline), keyboard, null));
            return new Sent(text.required("message_id").asLong(), Media.LINKS, null, null, deadline);
        } finally {
            for (Path path : temporary) {
                try {
                    fetcher.cleanup(path);
                } catch (RuntimeException e) {
                    // Сбой уборки не должен отменять учёт уже отправленной карточки или уборку второго файла.
                    log.warn("Модерация: не удалось убрать временный файл");
                }
            }
            log.info("Модерация: время карточки, мс: видео={}, запись={}, Telegram={}, всего={}, параллельно={}, ранняя={}",
                    TimeUnit.NANOSECONDS.toMillis(videoNanos), TimeUnit.NANOSECONDS.toMillis(recordingNanos),
                    TimeUnit.NANOSECONDS.toMillis(telegramNanos), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                    parallel, fast != null && fast.pending());
        }
    }

    private Sent early(RichVideo recording) {
        Instant deadline = Instant.now().plus(hold);
        if (recording != null) {
            try {
                var accepted = telegram(() -> client.sendReviewStats(claim.chatId(), recording,
                        ModerationCard.early(claim.card(), deadline, claim.offset(), Media.RECORDING, claim.statsUrl()),
                        keyboard));
                return new Sent(accepted.messageId(), Media.RECORDING, null, accepted.statsFileId(), deadline);
            } catch (TelegramException error) {
                checkRejection(error);
                // Как и у single, устаревший file_id заменяем файлом из хранилища один раз.
                if (error.getCode() == 400 && recording.fileId() != null && !stopped()) {
                    RichVideo fresh = load(Media.RECORDING, null);
                    return stopped() ? null : early(fresh);
                }
            }
        }
        if (stopped()) {
            return null;
        }
        String text = ModerationCard.early(claim.card(), deadline, claim.offset(), Media.LINKS, claim.statsUrl());
        var sent = telegram(() -> client.sendMessage(claim.chatId(), text, keyboard, null));
        return new Sent(sent.required("message_id").asLong(), Media.LINKS, null, null, deadline);
    }

    private boolean stopped() {
        return Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
    }

    private CompletableFuture<Optional<Path>> startRecording() {
        if (claim.fileId() != null || claim.statsFileId() != null || claim.statsUrl() == null
                || claim.statsUrl().isBlank() || claim.videoUrl() == null || claim.videoUrl().isBlank()) {
            return null;
        }
        try {
            // Выделенный пул без очереди. Скачивание с площадки остаётся в потоке отправителя.
            return CompletableFuture.supplyAsync(() -> download(Media.RECORDING), recordings);
        } catch (RejectedExecutionException busy) {
            return null; // оба файла подготовит сам отправитель, как раньше
        }
    }

    private RichVideo load(Media kind, String fileId) {
        if (fileId != null) {
            return new RichVideo(fileId, null);
        }
        if (kind == Media.RECORDING && claim.statsUrl() == null) {
            return null;
        }
        return remember(download(kind));
    }

    private Optional<Path> download(Media kind) {
        long start = System.nanoTime();
        try {
            if (kind == Media.VIDEO && claim.platform() == Platform.TIKTOK && !claim.card().trial()) {
                var key = new ModerationVideoFetcher.Candidate(claim.card().publicId(), claim.videoUrl());
                if (key.eligible()) {
                    var prepared = fetcher.prepared(key);
                    if (prepared.isPresent()) {
                        return prepared.get().or(() -> stopped() ? Optional.empty() : fetcher.afterPreparationFailed(key));
                    }
                }
            }
            return kind == Media.VIDEO
                    ? fetcher.fetch(claim.platform(), claim.videoUrl())
                    : fetcher.download(claim.statsUrl(), filename(kind));
        } finally {
            if (kind == Media.VIDEO) {
                videoNanos += System.nanoTime() - start;
            } else {
                recordingNanos += System.nanoTime() - start;
            }
        }
    }

    private RichVideo remember(Optional<Path> file) {
        return file.map(path -> {
            temporary.add(path);
            return new RichVideo(null, path);
        }).orElse(null);
    }

    private <T> T telegram(Supplier<T> request) {
        long start = System.nanoTime();
        try {
            return request.get();
        } finally {
            telegramNanos += System.nanoTime() - start;
        }
    }

    private Sent pair(RichVideo video, RichVideo recording) {
        if (stopped()) {
            return null;
        }
        Instant deadline = Instant.now().plus(hold);
        var sent = telegram(() -> client.sendReview(claim.chatId(), video, recording, caption(Media.BOTH, deadline), keyboard));
        return new Sent(sent.messageId(), Media.BOTH, sent.videoFileId(), sent.statsFileId(), deadline);
    }

    private Sent single(RichVideo source, Media kind) {
        if (source == null || stopped()) {
            return null;
        }
        Instant deadline = Instant.now().plus(hold);
        String caption = caption(kind, deadline);
        try {
            JsonNode sent = telegram(() -> source.fileId() != null
                    ? client.sendVideoById(claim.chatId(), source.fileId(), caption, keyboard)
                    : client.sendVideo(claim.chatId(), source.file(), filename(kind), caption, keyboard, null));
            String fileId = sent.path("video").path("file_id").asText(
                    sent.path("document").path("file_id").asText(source.fileId()));
            return new Sent(sent.required("message_id").asLong(), kind, kind.hasVideo() ? fileId : null,
                    kind.hasRecording() ? fileId : null, deadline);
        } catch (TelegramException e) {
            checkRejection(e);
            return source.fileId() != null && e.getCode() == 400 && !stopped() ? single(load(kind, null), kind) : null;
        }
    }

    private String filename(Media kind) {
        return claim.card().publicId() + (kind == Media.VIDEO ? ".mp4" : "-stats.mp4");
    }

    private String caption(Media media, Instant deadline) {
        return ModerationCard.text(claim.card(), deadline, claim.offset(), media, claim.statsUrl());
    }

    private void checkRejection(TelegramException error) {
        // При тайм-ауте или 5xx первое сообщение могло уйти. Не отправляем запасную карточку поверх него.
        if (error.getCode() != 400 && error.getCode() != 404 && error.getCode() != 413) {
            throw error;
        }
        log.info("Модерация: Telegram отклонил вложения ({}), пробуем другой формат", error.getCode());
    }
}
