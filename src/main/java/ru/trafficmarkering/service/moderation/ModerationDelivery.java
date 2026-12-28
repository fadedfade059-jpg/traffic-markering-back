package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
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
import java.util.function.BooleanSupplier;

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
    private final Object keyboard;
    private final List<Path> temporary = new ArrayList<>(2);

    ModerationDelivery(TelegramClient client, ModerationVideoFetcher fetcher, Claim claim, Duration hold,
                       BooleanSupplier cancelled) {
        this.client = client;
        this.fetcher = fetcher;
        this.claim = claim;
        this.hold = hold;
        this.cancelled = cancelled;
        this.keyboard = ModerationCard.decisionKeyboard(claim.assignmentId());
    }

    Sent send() {
        try {
            if (cancelled.getAsBoolean()) {
                return null;
            }
            RichVideo video = load(Media.VIDEO, claim.fileId());
            if (cancelled.getAsBoolean()) {
                return null;
            }
            RichVideo recording = load(Media.RECORDING, claim.statsFileId());
            for (int attempt = 0; video != null && recording != null; attempt++) {
                try {
                    return pair(video, recording);
                } catch (TelegramException e) {
                    checkRejection(e);
                    if (attempt > 0 || e.getCode() != 400 || cancelled.getAsBoolean()) {
                        break;
                    }
                    // Telegram не уточняет, какой file_id устарел. Если источник недоступен,
                    // второй файл всё ещё можно отправить в паре с его сохранённым file_id.
                    RichVideo newVideo = video.fileId() == null ? null : load(Media.VIDEO, null);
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
            if (sent != null || cancelled.getAsBoolean()) {
                return sent;
            }
            Instant deadline = Instant.now().plus(hold);
            JsonNode text = client.sendMessage(claim.chatId(), caption(Media.LINKS, deadline), keyboard, null);
            return new Sent(text.required("message_id").asLong(), Media.LINKS, null, null, deadline);
        } finally {
            temporary.forEach(fetcher::cleanup);
        }
    }

    private RichVideo load(Media kind, String fileId) {
        if (fileId != null) {
            return new RichVideo(fileId, null);
        }
        if (kind == Media.RECORDING && claim.statsUrl() == null) {
            return null;
        }
        var file = kind == Media.VIDEO
                ? fetcher.fetch(claim.platform(), claim.videoUrl())
                : fetcher.download(claim.statsUrl(), filename(kind));
        return file.map(path -> {
            temporary.add(path);
            return new RichVideo(null, path);
        }).orElse(null);
    }

    private Sent pair(RichVideo video, RichVideo recording) {
        if (cancelled.getAsBoolean()) {
            return null;
        }
        Instant deadline = Instant.now().plus(hold);
        var sent = client.sendReview(claim.chatId(), video, recording, caption(Media.BOTH, deadline), keyboard);
        return new Sent(sent.messageId(), Media.BOTH, sent.videoFileId(), sent.statsFileId(), deadline);
    }

    private Sent single(RichVideo source, Media kind) {
        if (source == null || cancelled.getAsBoolean()) {
            return null;
        }
        Instant deadline = Instant.now().plus(hold);
        String caption = caption(kind, deadline);
        try {
            JsonNode sent = source.fileId() != null
                    ? client.sendVideoById(claim.chatId(), source.fileId(), caption, keyboard)
                    : client.sendVideo(claim.chatId(), source.file(), filename(kind), caption, keyboard, null);
            String fileId = sent.path("video").path("file_id").asText(
                    sent.path("document").path("file_id").asText(source.fileId()));
            return new Sent(sent.required("message_id").asLong(), kind, kind.hasVideo() ? fileId : null,
                    kind.hasRecording() ? fileId : null, deadline);
        } catch (TelegramException e) {
            checkRejection(e);
            return source.fileId() != null && e.getCode() == 400 ? single(load(kind, null), kind) : null;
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
        log.info("Модерация: Telegram отклонил вложения заявки {} ({}), пробуем другой формат",
                claim.assignmentId(), error.getCode());
    }
}
