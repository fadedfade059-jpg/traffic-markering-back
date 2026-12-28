package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.controller.FileController;
import ru.trafficmarkering.service.studio.StudioStorage;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

/** Подтверждение перевода из ответа в боте хранится вместе с чеками, загруженными из админки. */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayoutProofStorage {

    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private final ModerationTelegram telegram;
    private final StudioStorage storage;

    public String store(JsonNode message) {
        if (message == null || message.hasNonNull("media_group_id")) {
            throw invalidProof();
        }
        JsonNode photos = message.path("photo");
        boolean photo = photos.isArray() && !photos.isEmpty();
        if (photo == message.hasNonNull("document")) {
            throw invalidProof();
        }
        JsonNode file = photo ? largestPhoto(photos) : message.path("document");
        Format format = photo ? Format.JPEG : switch (file.path("mime_type").asText("")) {
            case "image/jpeg" -> Format.JPEG;
            case "image/png" -> Format.PNG;
            case "application/pdf" -> Format.PDF;
            default -> throw invalidProof();
        };
        // Берём только идентификатор Telegram. Имя, путь и ссылки из сообщения не используются.
        String fileId = file.path("file_id").textValue();
        if (fileId == null || !fileId.matches("[A-Za-z0-9_-]{1,512}")) {
            throw invalidProof();
        }
        if (file.path("file_size").asLong() > MAX_BYTES) {
            throw tooLarge();
        }

        Path temp = null;
        try {
            temp = Files.createTempFile("offer-payout-", ".tmp");
            try {
                telegram.client().download(fileId, temp, MAX_BYTES);
            } catch (RuntimeException e) {
                if (e instanceof TelegramException error && error.getCode() == 413) {
                    throw tooLarge();
                }
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Не удалось получить файл из Telegram. Отправьте его ещё раз.");
            }
            if (Files.size(temp) > MAX_BYTES) {
                throw tooLarge();
            }
            try (var input = Files.newInputStream(temp)) {
                if (!Arrays.equals(format.signature, input.readNBytes(format.signature.length))) {
                    throw invalidProof();
                }
            }
            String key = FileController.TRANSFER_PROOF_PREFIX + "/" + UUID.randomUUID() + format.extension;
            try {
                storage.upload(temp, key, format.mime);
            } catch (RuntimeException e) {
                throw storageFailure();
            }
            return key;
        } catch (IOException e) {
            throw storageFailure();
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException e) {
                    log.warn("Не удалось удалить временный файл подтверждения выплаты");
                }
            }
        }
    }

    private static JsonNode largestPhoto(JsonNode photos) {
        JsonNode largest = photos.get(0);
        long pixels = 0;
        for (JsonNode candidate : photos) {
            long area = (long) candidate.path("width").asInt() * candidate.path("height").asInt();
            if (area >= pixels) {
                largest = candidate;
                pixels = area;
            }
        }
        return largest;
    }

    private static ResponseStatusException invalidProof() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Пришлите один чек как фото или файл JPEG, PNG или PDF без группировки в альбом.");
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Размер чека не должен превышать 8 МБ.");
    }

    private static ResponseStatusException storageFailure() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Не удалось сохранить подтверждение выплаты. Отправьте файл ещё раз.");
    }

    private enum Format {
        JPEG("image/jpeg", ".jpg", "ffd8ff"),
        PNG("image/png", ".png", "89504e470d0a1a0a"),
        PDF("application/pdf", ".pdf", "255044462d");

        final String mime;
        final String extension;
        final byte[] signature;

        Format(String mime, String extension, String signature) {
            this.mime = mime;
            this.extension = extension;
            this.signature = HexFormat.of().parseHex(signature);
        }
    }
}
