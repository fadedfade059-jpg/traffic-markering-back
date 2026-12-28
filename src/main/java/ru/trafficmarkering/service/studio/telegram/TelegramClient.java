package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.delivery.DeliveryGuard.Bot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Тонкий клиент Bot API. Обновления приходят вебхуком, здесь только исходящие вызовы. */
@Slf4j
@Component
public class TelegramClient {

    /** Ошибка Bot API с описанием от Telegram */
    public static class TelegramException extends RuntimeException {
        private final int code;

        private final Integer retryAfterSeconds;

        public TelegramException(int code, String description) {
            this(code, description, null);
        }

        private TelegramException(int code, String description, Integer retryAfterSeconds) {
            super(description);
            this.code = code;
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public Integer getRetryAfterSeconds() {
            return retryAfterSeconds;
        }

        public int getCode() {
            return code;
        }
    }

    private final StudioProperties.Telegram config;
    private final ObjectMapper json;
    private final HttpClient http;
    private final DeliveryGuard guard;
    private final Bot bot;
    private final String testBase;
    private volatile boolean verified;

    @Autowired
    public TelegramClient(StudioProperties properties,ObjectMapper json,DeliveryGuard guard) {
        this(properties.getTelegram(),json,guard,Bot.STUDIO);
    }

    public TelegramClient(StudioProperties properties,ObjectMapper json) {
        this(properties.getTelegram(),json);
    }

    public TelegramClient(StudioProperties.Telegram config,ObjectMapper json) {
        this(config,json,DeliveryGuard.standard(),Bot.STUDIO);
    }

    public TelegramClient(StudioProperties.Telegram config,ObjectMapper json,DeliveryGuard guard,Bot bot) {
        this.config = config;
        this.json = json;
        this.guard = guard;
        this.bot = bot;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(guard.restricted() ? HttpClient.Redirect.NEVER : HttpClient.Redirect.NORMAL).build();
        testBase = guard.restricted() && config.enabled() ? configuredBase() : null;
    }

    public boolean enabled() {
        return config.enabled() && (!guard.restricted() || verified && pinned() && allowedBot());
    }

    private boolean allowedBot() {
        return !guard.studioOnly() || bot == Bot.STUDIO && guard.studioWindowOpen();
    }

    private String configuredBase() {
        return config.getApiUrl().replaceAll("/+$", "") + "/bot" + config.getBotToken();
    }

    private boolean pinned() {
        return testBase != null && "https://api.telegram.org".equals(config.getApiUrl())
                && testBase.equals(configuredBase());
    }

    boolean matchesBotId(long id) {
        return id > 0 && pinned() && config.getBotToken().startsWith(id + ":");
    }

    private String base() {
        if (!guard.restricted()) return configuredBase();
        if (!pinned() || !allowedBot()) throw new DeliveryGuard.Blocked();
        return testBase;
    }

    // Only the startup check can perform control-plane requests in test mode.
    void verified(boolean value) { verified = value; }

    JsonNode inspect(String method) {
        if (!guard.restricted() || !(method.equals("getMe") || method.equals("getWebhookInfo")))
            throw new DeliveryGuard.Blocked();
        return request(method,Map.of(),Duration.ofSeconds(10));
    }

    void registerTestHook(String url,String secret) {
        if (!guard.restricted() || guard.studioOnly() || !config.isRegisterWebhook() || !TestTelegramStartup.expectedUrl(bot).equals(url))
            throw new DeliveryGuard.Blocked();
        JsonNode result=request("setWebhook",Map.of("url",url,"secret_token",secret,
                "allowed_updates",List.of("message","callback_query"),"max_connections",20),Duration.ofSeconds(15));
        if (!result.isBoolean() || !result.booleanValue()) throw new DeliveryGuard.Blocked();
    }

    private void requireRecipient(Object value) {
        if (!guard.restricted()) return;
        if (!enabled() || !(value instanceof Long || value instanceof Integer)) throw new DeliveryGuard.Blocked();
        long chat = ((Number)value).longValue();
        if (bot == Bot.STUDIO) {
            if (!guard.allowsStudioChat(chat)) throw new DeliveryGuard.Blocked();
        } else {
            guard.requireChat(chat);
        }
    }

    private void check(String method,Map<String, ?> params) {
        if (!guard.restricted()) return;
        if (!enabled() || params==null || params.containsKey("business_connection_id")
                || params.containsKey("inline_message_id") || params.containsKey("from_chat_id"))
            throw new DeliveryGuard.Blocked();
        switch (method) {
            case "getMe" -> { }
            case "getFile", "getStickerSet" -> {
                if (guard.studioOnly() && !guard.studioActivated()) throw new DeliveryGuard.Blocked();
            }
            case "answerCallbackQuery" -> guard.requireCallback(bot,params.get("callback_query_id"));
            case "sendMessage", "sendVideo", "sendRichMessage", "editMessageText", "editMessageCaption",
                 "editMessageReplyMarkup", "deleteMessage" -> requireRecipient(params.get("chat_id"));
            default -> throw new DeliveryGuard.Blocked();
        }
    }

    /**
     * Перед переходом на свой сервер Bot API бота нужно разлогинить в облаке, иначе обновления могут теряться.
     * Повторный вызов безвреден: облако отвечает ошибкой, её игнорируем.
     */
    public void logOutFromCloud() {
        if (guard.restricted()) throw new DeliveryGuard.Blocked();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot" + config.getBotToken() + "/logOut"))
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            log.info("Видео-студия: logOut из облака Telegram — HTTP {}", status);
        } catch (IOException e) {
            log.warn("Видео-студия: logOut из облака Telegram не удался: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public JsonNode call(String method, Map<String, ?> params) {
        return call(method, params, Duration.ofSeconds(40));
    }

    private JsonNode call(String method, Map<String, ?> params, Duration timeout) {
        if (guard.restricted() && params!=null) params=new LinkedHashMap<>(params);
        check(method,params);
        return request(method,params,timeout);
    }

    private JsonNode request(String method, Map<String, ?> params, Duration timeout) {
        try {
            String body = json.writeValueAsString(params == null ? Map.of() : params);
            HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/" + method))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            return unwrap(http.send(request, HttpResponse.BodyHandlers.ofByteArray()),method);
        } catch (IOException e) {
            throw new TelegramException(0, guard.restricted() ? "Telegram transport error" : "Telegram недоступен: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TelegramException(0, "interrupted");
        }
    }

    private JsonNode unwrap(HttpResponse<byte[]> response,String method) throws IOException {
        JsonNode node = json.readTree(response.body());
        JsonNode ok = node.path("ok");
        if (!ok.isBoolean() || !ok.booleanValue()) {
            // A malformed response is an unknown acknowledgement, even if it mentions 429.
            JsonNode error = node.path("error_code");
            int code = ok.isBoolean() && error.isIntegralNumber() && error.canConvertToInt() ? error.intValue() : 0;
            JsonNode retry = node.path("parameters").path("retry_after");
            Integer seconds = code == 429 && retry.isIntegralNumber() && retry.canConvertToInt() && retry.intValue() > 0
                    ? retry.intValue() : null;
            throw new TelegramException(code, guard.restricted() ? "Bot API error" :
                    node.path("description").asText("Bot API error"), seconds);
        }
        if (guard.restricted() && response.statusCode()!=200)
            throw new TelegramException(0,"Unknown Telegram acknowledgement");
        var result = node.path("result");
        if (guard.restricted() && method.startsWith("send") &&
                (!result.path("message_id").isIntegralNumber() || !result.path("message_id").canConvertToLong()
                        || result.path("message_id").longValue()<=0)) {
            throw new TelegramException(0,"Unknown Telegram acknowledgement");
        }
        return result;
    }

    // ───────── удобные обёртки ─────────

    public JsonNode sendMessage(long chatId, String html, Object replyMarkup, Long replyTo) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("text", html);
        params.put("parse_mode", "HTML");
        params.put("link_preview_options", Map.of("is_disabled", true));
        if (replyMarkup != null) {
            params.put("reply_markup", replyMarkup);
        }
        if (replyTo != null) {
            params.put("reply_parameters", Map.of("message_id", replyTo, "allow_sending_without_reply", true));
        }
        return callWithEmoji("sendMessage", params);
    }

    /** Правка без запасного нового сообщения: для прогресса, где лишние сообщения — спам */
    public boolean tryEditMessage(long chatId, long messageId, String html) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("message_id", messageId);
        params.put("text", html);
        params.put("parse_mode", "HTML");
        try {
            callWithEmoji("editMessageText", params);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public void editMessage(long chatId, long messageId, String html, Object replyMarkup) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("message_id", messageId);
        params.put("text", html);
        params.put("parse_mode", "HTML");
        params.put("link_preview_options", Map.of("is_disabled", true));
        if (replyMarkup != null) {
            params.put("reply_markup", replyMarkup);
        }
        try {
            callWithEmoji("editMessageText", params);
        } catch (TelegramException e) {
            // «message is not modified» — не ошибка; остальное шлём новым сообщением
            if (guard.restricted()) throw e;
            if (!e.getMessage().contains("not modified")) {
                sendMessage(chatId, html, replyMarkup, null);
            }
        }
    }

    /**
     * Текст и кнопки с иконками пака. Если Telegram отверг кастомные эмодзи (400) — то же сообщение
     * уходит с обычными, чтобы пользователь его не потерял.
     */
    private JsonNode callWithEmoji(String method, Map<String, Object> params) {
        Map<String, Object> fancy = withEmoji(params);
        if (fancy.equals(params)) {
            return call(method, params);
        }
        try {
            return call(method, fancy);
        } catch (TelegramException e) {
            if (e.getCode() != 400 || e.getMessage().contains("not modified")) {
                throw e;
            }
            log.warn("Telegram: {} с кастомными эмодзи отклонён ({}), шлю с обычными", method, e.getMessage());
            return call(method, params);
        }
    }

    private Map<String, Object> withEmoji(Map<String, Object> params) {
        if (!config.isCustomEmoji()) {
            return params;
        }
        Map<String, Object> result = new LinkedHashMap<>(params);
        if (params.get("text") instanceof String text) {
            result.put("text", TelegramEmoji.html(text));
        }
        if (params.get("caption") instanceof String caption) {
            result.put("caption", TelegramEmoji.html(caption));
        }
        if (params.containsKey("reply_markup")) {
            result.put("reply_markup", TelegramEmoji.markup(params.get("reply_markup")));
        }
        return result;
    }

    /** Один из двух источников. file_id относится к боту, отправляющему карточку. */
    public record RichVideo(String fileId, Path file) {
        public RichVideo {
            if ((fileId == null) == (file == null) || (fileId != null && fileId.isBlank())) {
                throw new IllegalArgumentException("Expected one video source");
            }
        }

        String reference(String name) {
            return fileId == null ? "attach://" + name : fileId;
        }
    }

    public record RichDelivery(long messageId, String videoFileId, String statsFileId) {}

    /** Один message_id для ролика, записи статистики, текста и кнопок. */
    public RichDelivery sendReview(long chatId, RichVideo video, RichVideo stats, String html, Object replyMarkup) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("rich_message", reviewContent(video.reference("clip"), stats.reference("stats"), html));
        if (replyMarkup != null) {
            params.put("reply_markup", replyMarkup);
        }
        JsonNode sent;
        if (video.file() == null && stats.file() == null) {
            sent = call("sendRichMessage", params);
        } else {
            sent = uploadReview(params, video, stats);
        }
        long id = sent.path("message_id").asLong();
        if (id <= 0) {
            throw new TelegramException(0, "sendRichMessage: no message id");
        }
        // Файлы в ответе идут в порядке блоков. Если формат ответа изменится,
        // не отправляем дубликат уже доставленного сообщения.
        JsonNode blocks = sent.path("rich_message").path("blocks");
        List<JsonNode> videos = blocks.findValues("video");
        return new RichDelivery(id, cachedId(videos, 0, video), cachedId(videos, 1, stats));
    }

    private static String cachedId(List<JsonNode> videos, int i, RichVideo source) {
        return videos.size() == 2 ? videos.get(i).path("file_id").asText(source.fileId()) : source.fileId();
    }

    public boolean editReview(long chatId, long messageId, String videoFileId, String statsFileId, String html) {
        if (videoFileId == null || statsFileId == null) {
            return false;
        }
        try {
            call("editMessageText", Map.of(
                    "chat_id", chatId, "message_id", messageId,
                    "rich_message", reviewContent(videoFileId, statsFileId, html),
                    "reply_markup", keyboard(List.of())));
            return true;
        } catch (TelegramException e) {
            return e.getMessage() != null && e.getMessage().contains("not modified");
        }
    }

    private static Map<String, Object> reviewContent(String video, String stats, String html) {
        String collage = "<tg-collage><video src=\"tg://video?id=clip\"></video>"
                + "<video src=\"tg://video?id=stats\"></video>"
                + "</tg-collage>";
        String text = html.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "<br>");
        return Map.of("html", collage + "<p>" + text + "</p>", "skip_entity_detection", true,
                "media", List.of(reviewItem("clip", video), reviewItem("stats", stats)));
    }

    private static Map<String, Object> reviewItem(String id, String reference) {
        return Map.of("id", id, "media", Map.of("type", "video", "media", reference, "supports_streaming", true));
    }

    /** Потоковая загрузка обоих файлов без размещения видео целиком в памяти. */
    private JsonNode uploadReview(Map<String, Object> params, RichVideo video, RichVideo stats) {
        requireRecipient(params.get("chat_id"));
        String method = "sendRichMessage";
        String boundary = "----offer" + UUID.randomUUID().toString().replace("-", "");
        try {
            ByteArrayOutputStream fields = new ByteArrayOutputStream();
            for (var field : params.entrySet()) {
                writeField(fields, boundary, field.getKey(), json.writeValueAsString(field.getValue()));
            }
            List<HttpRequest.BodyPublisher> parts = new ArrayList<>();
            parts.add(HttpRequest.BodyPublishers.ofByteArray(fields.toByteArray()));
            appendVideo(parts, boundary, "clip", video.file());
            appendVideo(parts, boundary, "stats", stats.file());
            parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary + "--\r\n"));
            HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/sendRichMessage"))
                    .timeout(Duration.ofMinutes(8))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new)))
                    .build();
            return unwrap(http.send(request, HttpResponse.BodyHandlers.ofByteArray()),method);
        } catch (IOException e) {
            throw new TelegramException(0, guard.restricted() ? "Telegram transport error" : "sendRichMessage failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TelegramException(0, "interrupted");
        }
    }

    private static void appendVideo(List<HttpRequest.BodyPublisher> parts, String boundary, String name, Path file)
            throws IOException {
        if (file != null) {
            parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary
                    + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + name
                    + ".mp4\"\r\nContent-Type: video/mp4\r\n\r\n"));
            parts.add(HttpRequest.BodyPublishers.ofFile(file));
            parts.add(HttpRequest.BodyPublishers.ofString("\r\n"));
        }
    }

    /** Видео, уже лежащее в Telegram, по file_id — без повторной загрузки */
    public JsonNode sendVideoById(long chatId, String fileId, String caption, Object replyMarkup) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("video", fileId);
        params.put("supports_streaming", true);
        params.put("caption", caption);
        params.put("parse_mode", "HTML");
        if (replyMarkup != null) {
            params.put("reply_markup", replyMarkup);
        }
        return callWithEmoji("sendVideo", params);
    }

    /** Правит подпись под видео; false — Telegram отказал (сообщение удалено и т. п.) */
    public boolean editCaption(long chatId, long messageId, String caption, Object replyMarkup) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("message_id", messageId);
        params.put("caption", caption);
        params.put("parse_mode", "HTML");
        params.put("reply_markup", replyMarkup != null ? replyMarkup : Map.of("inline_keyboard", List.of()));
        try {
            callWithEmoji("editMessageCaption", params);
            return true;
        } catch (TelegramException e) {
            return e.getMessage() != null && e.getMessage().contains("not modified");
        }
    }

    /** Меняет только кнопки под сообщением */
    public void editMarkup(long chatId, long messageId, Object replyMarkup) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("chat_id", chatId);
        params.put("message_id", messageId);
        params.put("reply_markup", replyMarkup != null ? replyMarkup : Map.of("inline_keyboard", List.of()));
        try {
            callWithEmoji("editMessageReplyMarkup", params);
        } catch (TelegramException e) {
            log.debug("editMessageReplyMarkup: {}", e.getMessage());
        }
    }

    /** Удаляет сообщение; Telegram разрешает это боту в личке в течение 48 часов */
    public boolean deleteMessage(long chatId, long messageId) {
        try {
            call("deleteMessage", Map.of("chat_id", chatId, "message_id", messageId));
            return true;
        } catch (TelegramException e) {
            log.debug("deleteMessage: {}", e.getMessage());
            return false;
        }
    }

    public void answerCallback(String callbackId, String text) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("callback_query_id", callbackId);
        if (text != null) {
            params.put("text", text);
        }
        try {
            call("answerCallbackQuery", params);
        } catch (TelegramException e) {
            log.debug("answerCallbackQuery: {}", e.getMessage());
        }
    }

    /** Скачивает файл из Telegram; бросает TelegramException, если файл больше лимита */
    public void download(String fileId, Path target, long limit) {
        // свой сервер в режиме --local сам скачивает файл из Telegram внутри getFile — большой ролик идёт минуты
        JsonNode file = call("getFile", Map.of("file_id", fileId), Duration.ofMinutes(10));
        long size = file.path("file_size").asLong(0);
        if (size > limit) {
            throw new TelegramException(413, "too large");
        }
        String path = file.path("file_path").asText("");
        if (path.isEmpty()) {
            throw new TelegramException(400, "no file path");
        }
        // --local: file_path — абсолютный путь на сервере Bot API, nginx того же сервиса отдаёт файл по нему
        if (guard.restricted() && (!enabled() || path.startsWith("/") || path.contains("..")
                || !path.matches("[A-Za-z0-9_./-]+"))) throw new DeliveryGuard.Blocked();
        URI uri = URI.create(config.getApiUrl().replaceAll("/+$", "")
                + (path.startsWith("/") ? path : "/file/bot" + config.getBotToken() + "/" + path));
        try {
            HttpResponse<InputStream> response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                response.body().close();
                throw new TelegramException(response.statusCode(), "download failed");
            }
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
                byte[] buffer = new byte[256 * 1024];
                long total = 0;
                int read;
                while ((read = in.read(buffer)) > 0) {
                    total += read;
                    if (total > limit) {
                        throw new TelegramException(413, "too large");
                    }
                    out.write(buffer, 0, read);
                }
            }
        } catch (IOException e) {
            throw new TelegramException(0, guard.restricted() ? "Telegram transport error" : "download failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TelegramException(0, "interrupted");
        }
    }

    /** sendVideo с загрузкой файла (multipart); возвращает отправленное сообщение */
    public JsonNode sendVideo(long chatId, Path file, String filename, String caption, Object replyMarkup, Long replyTo) {
        requireRecipient(chatId);
        String method = "sendVideo";
        if (guard.restricted()) filename="studio.mp4";
        String boundary = "----offer" + UUID.randomUUID().toString().replace("-", "");
        try {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            writeField(head, boundary, "chat_id", String.valueOf(chatId));
            writeField(head, boundary, "supports_streaming", "true");
            if (caption != null) {
                writeField(head, boundary, "caption", config.isCustomEmoji() ? TelegramEmoji.html(caption) : caption);
                writeField(head, boundary, "parse_mode", "HTML");
            }
            if (replyMarkup != null) {
                writeField(head, boundary, "reply_markup", json.writeValueAsString(
                        config.isCustomEmoji() ? TelegramEmoji.markup(replyMarkup) : replyMarkup));
            }
            if (replyTo != null) {
                writeField(head, boundary, "reply_parameters",
                        json.writeValueAsString(Map.of("message_id", replyTo, "allow_sending_without_reply", true)));
            }
            head.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"video\"; filename=\""
                    + filename.replace("\"", "") + "\"\r\nContent-Type: video/mp4\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
            HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.concat(
                    HttpRequest.BodyPublishers.ofByteArray(head.toByteArray()),
                    HttpRequest.BodyPublishers.ofFile(file),
                    HttpRequest.BodyPublishers.ofByteArray(tail));
            HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/sendVideo"))
                    .timeout(Duration.ofMinutes(15))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(body)
                    .build();
            return unwrap(http.send(request, HttpResponse.BodyHandlers.ofByteArray()),method);
        } catch (IOException e) {
            throw new TelegramException(0, guard.restricted() ? "Telegram transport error" : "sendVideo failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TelegramException(0, "interrupted");
        }
    }

    private static void writeField(ByteArrayOutputStream out, String boundary, String name, String value) throws IOException {
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(value.getBytes(StandardCharsets.UTF_8));
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    // ───────── разметка ─────────

    public static Map<String, Object> keyboard(List<List<Map<String, Object>>> rows) {
        return Map.of("inline_keyboard", rows);
    }

    public static Map<String, Object> button(String text, String callbackData) {
        return Map.of("text", text, "callback_data", callbackData);
    }

    public static Map<String, Object> urlButton(String text, String url) {
        return Map.of("text", text, "url", url);
    }

    /** Кнопка мини-приложения; Telegram принимает только HTTPS — иначе обычная ссылка (локальная разработка) */
    public static Map<String, Object> appButton(String text, String url) {
        if (url != null && url.startsWith("https://")) {
            return Map.of("text", text, "web_app", Map.of("url", url));
        }
        return urlButton(text, url);
    }

    public static String escape(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
