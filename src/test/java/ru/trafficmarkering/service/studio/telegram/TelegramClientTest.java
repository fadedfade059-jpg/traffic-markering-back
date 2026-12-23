package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.trafficmarkering.config.StudioProperties;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Клиент Bot API против локальной заглушки на HttpServer: какие запросы уходят и как разбираются ответы.
 * В настоящий Telegram ничего не уходит.
 */
class TelegramClientTest {

    private static final String TOKEN = "T0KEN";

    /** Что пришло на заглушку */
    record Hit(String method, String path, String contentType, String body) {
        JsonNode json() {
            try {
                return new ObjectMapper().readTree(body.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Ответ заглушки: статус и тело */
    record Answer(int status, byte[] body) {
        static Answer ok(String resultJson) {
            return new Answer(200, ("{\"ok\":true,\"result\":" + resultJson + "}").getBytes(StandardCharsets.UTF_8));
        }

        static Answer error(int code, String description) {
            return new Answer(200, ("{\"ok\":false,\"error_code\":" + code + ",\"description\":\"" + description + "\"}")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    private final ObjectMapper json = new ObjectMapper();
    private final List<Hit> hits = new CopyOnWriteArrayList<>();
    /** Ответы по пути; функция получает номер обращения к этому пути (с 0) */
    private final Map<String, Function<Integer, Answer>> answers = new ConcurrentHashMap<>();
    private final Map<String, Integer> counters = new ConcurrentHashMap<>();
    private HttpServer server;
    private StudioProperties.Telegram config;
    private TelegramClient client;

    @TempDir
    Path dir;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        config = new StudioProperties.Telegram();
        config.setBotToken(TOKEN);
        config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        config.setCustomEmoji(false);
        client = new TelegramClient(config, json);
    }

    @AfterEach
    void stop() {
        server.stop(0);
        TelegramEmoji.reset();
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        hits.add(new Hit(exchange.getRequestMethod(), path, exchange.getRequestHeaders().getFirst("Content-Type"),
                new String(body, StandardCharsets.ISO_8859_1)));
        int n = counters.merge(path, 1, Integer::sum) - 1;
        Answer answer = answers.getOrDefault(path, i -> Answer.ok("true")).apply(n);
        exchange.sendResponseHeaders(answer.status(), answer.body().length == 0 ? -1 : answer.body().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(answer.body());
        }
    }

    private String api(String method) {
        return "/bot" + TOKEN + "/" + method;
    }

    private void answer(String method, Answer answer) {
        answers.put(api(method), i -> answer);
    }

    private List<Hit> hits(String method) {
        return hits.stream().filter(h -> h.path().equals(api(method))).toList();
    }

    private String utf8(Hit hit) {
        return new String(hit.body().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    // ───────── вызовы и ответы ─────────

    @Test
    void enabledDependsOnToken() {
        assertThat(client.enabled()).isTrue();
        config.setBotToken(" ");
        assertThat(client.enabled()).isFalse();
    }

    @Test
    void callPostsJsonAndReturnsResult() {
        answer("getMe", Answer.ok("{\"username\":\"offer_bot\"}"));

        JsonNode result = client.call("getMe", null);

        assertThat(result.path("username").asText()).isEqualTo("offer_bot");
        Hit hit = hits("getMe").get(0);
        assertThat(hit.method()).isEqualTo("POST");
        assertThat(hit.contentType()).isEqualTo("application/json");
        assertThat(hit.body()).isEqualTo("{}");
    }

    @Test
    void apiErrorBecomesTelegramExceptionWithCode() {
        answer("getMe", Answer.error(401, "Unauthorized"));

        assertThatThrownBy(() -> client.call("getMe", Map.of()))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(401);
                    assertThat(e.getMessage()).isEqualTo("Unauthorized");
                });
    }

    @Test
    void garbageResponseMeansTelegramUnavailable() {
        answer("getMe", new Answer(502, "<html>bad gateway</html>".getBytes(StandardCharsets.UTF_8)));

        assertThatThrownBy(() -> client.call("getMe", Map.of()))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> {
                    assertThat(e.getCode()).isZero();
                    assertThat(e.getMessage()).startsWith("Telegram недоступен");
                });
    }

    @Test
    void interruptedCallKeepsInterruptFlag() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        answers.put(api("getMe"), i -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Answer.ok("{}");
        });
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> client.call("getMe", Map.of()))
                    .isInstanceOfSatisfying(TelegramClient.TelegramException.class,
                            e -> assertThat(e.getMessage()).isEqualTo("interrupted"));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
            release.countDown();
        }
    }

    // ───────── сообщения ─────────

    @Test
    void sendMessageWithMarkupAndReply() {
        answer("sendMessage", Answer.ok("{\"message_id\":77}"));

        JsonNode sent = client.sendMessage(555L, "<b>Привет</b>",
                TelegramClient.keyboard(List.of(List.of(TelegramClient.button("Ок", "q")))), 10L);

        assertThat(sent.path("message_id").asLong()).isEqualTo(77L);
        JsonNode body = hits("sendMessage").get(0).json();
        assertThat(body.path("chat_id").asLong()).isEqualTo(555L);
        assertThat(body.path("text").asText()).isEqualTo("<b>Привет</b>");
        assertThat(body.path("parse_mode").asText()).isEqualTo("HTML");
        assertThat(body.path("link_preview_options").path("is_disabled").asBoolean()).isTrue();
        assertThat(body.path("reply_markup").path("inline_keyboard").get(0).get(0).path("callback_data").asText()).isEqualTo("q");
        assertThat(body.path("reply_parameters").path("message_id").asLong()).isEqualTo(10L);
        assertThat(body.path("reply_parameters").path("allow_sending_without_reply").asBoolean()).isTrue();
    }

    @Test
    void sendMessageWithoutMarkupAndReplyOmitsThem() {
        client.sendMessage(555L, "текст", null, null);

        JsonNode body = hits("sendMessage").get(0).json();
        assertThat(body.has("reply_markup")).isFalse();
        assertThat(body.has("reply_parameters")).isFalse();
    }

    @Test
    void customEmojiAreSentAsTgEmojiAndButtonIcons() {
        config.setCustomEmoji(true);

        client.sendMessage(555L, "✅ Готово", TelegramClient.keyboard(List.of(List.of(
                TelegramClient.appButton("📱 Открыть Offer", "https://x")))), null);

        List<Hit> sent = hits("sendMessage");
        assertThat(sent).hasSize(1);
        JsonNode body = sent.get(0).json();
        assertThat(body.path("text").asText()).contains("<tg-emoji emoji-id=\"5774022692642492953\">✅</tg-emoji>");
        JsonNode button = body.path("reply_markup").path("inline_keyboard").get(0).get(0);
        assertThat(button.path("text").asText()).isEqualTo("Открыть Offer");
        assertThat(button.path("icon_custom_emoji_id").asText()).isEqualTo("5942734685976138521");
    }

    @Test
    void customEmojiRejectedByTelegramFallsBackToPlain() {
        config.setCustomEmoji(true);
        answers.put(api("sendMessage"), n -> n == 0 ? Answer.error(400, "Bad Request: invalid custom emoji")
                : Answer.ok("{\"message_id\":5}"));

        JsonNode sent = client.sendMessage(555L, "✅ Готово", null, null);

        assertThat(sent.path("message_id").asLong()).isEqualTo(5L);
        List<Hit> calls = hits("sendMessage");
        assertThat(calls).hasSize(2);
        assertThat(calls.get(0).json().path("text").asText()).contains("tg-emoji");
        assertThat(calls.get(1).json().path("text").asText()).isEqualTo("✅ Готово");
    }

    @Test
    void customEmojiNonBadRequestErrorIsNotRetried() {
        config.setCustomEmoji(true);
        answer("sendMessage", Answer.error(403, "Forbidden: bot was blocked by the user"));

        assertThatThrownBy(() -> client.sendMessage(555L, "✅ Готово", null, null))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        assertThat(hits("sendMessage")).hasSize(1);
    }

    @Test
    void customEmojiWithoutAnyEmojiGoesOnce() {
        config.setCustomEmoji(true);
        answer("sendMessage", Answer.error(400, "Bad Request: chat not found"));

        assertThatThrownBy(() -> client.sendMessage(555L, "просто текст", null, null))
                .isInstanceOf(TelegramClient.TelegramException.class);
        // эмодзи нет — запасной отправки нет, запрос один
        assertThat(hits("sendMessage")).hasSize(1);
    }

    @Test
    void tryEditMessageReportsSuccess() {
        assertThat(client.tryEditMessage(555L, 9L, "50%")).isTrue();
        JsonNode body = hits("editMessageText").get(0).json();
        assertThat(body.path("message_id").asLong()).isEqualTo(9L);
        assertThat(body.has("link_preview_options")).isFalse();

        answer("editMessageText", Answer.error(400, "Bad Request: message to edit not found"));
        assertThat(client.tryEditMessage(555L, 9L, "60%")).isFalse();
    }

    @Test
    void editMessageSuccessDoesNotSendNew() {
        client.editMessage(555L, 9L, "новый текст", TelegramClient.keyboard(List.of()));

        assertThat(hits("editMessageText")).hasSize(1);
        assertThat(hits("editMessageText").get(0).json().has("reply_markup")).isTrue();
        assertThat(hits("sendMessage")).isEmpty();
    }

    @Test
    void editMessageNotModifiedIsSilent() {
        answer("editMessageText", Answer.error(400, "Bad Request: message is not modified"));

        client.editMessage(555L, 9L, "тот же текст", null);

        assertThat(hits("sendMessage")).isEmpty();
    }

    @Test
    void editMessageFailureFallsBackToNewMessage() {
        answer("editMessageText", Answer.error(400, "Bad Request: message to edit not found"));

        client.editMessage(555L, 9L, "текст", null);

        List<Hit> sent = hits("sendMessage");
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).json().path("text").asText()).isEqualTo("текст");
    }

    private static final String REVIEW_RESPONSE = """
            {"message_id":88,"rich_message":{"blocks":[{"type":"collage","blocks":[
              {"type":"video","video":{"file_id":"clip_321"}},
              {"type":"video","video":{"file_id":"stats_456"}}
            ]},{"type":"paragraph"}]}}
            """;

    private static final String STATS_RESPONSE = """
            {"message_id":88,"rich_message":{"blocks":[
              {"type":"video","video":{"file_id":"stats_456"}},{"type":"paragraph"}
            ]}}
            """;

    @Test
    void reviewSendsStatsEarlyThenAddsOnlyTheClipToTheSameMessage() throws Exception {
        var stats = new TelegramClient.RichVideo(null, Files.writeString(dir.resolve("stats.mp4"), "stats-bytes"));
        var clip = new TelegramClient.RichVideo(null, Files.writeString(dir.resolve("clip.mp4"), "clip-bytes"));
        var buttons = TelegramClient.keyboard(List.of(List.of(TelegramClient.button("Принять", "ok:73"))));
        answer("sendRichMessage", Answer.ok(STATS_RESPONSE));
        answer("editMessageText", Answer.ok(REVIEW_RESPONSE));

        var early = client.sendReviewStats(555, stats, "Статистика\nЗагружаем ролик", null);
        assertThat(early).isEqualTo(new TelegramClient.RichDelivery(88, null, "stats_456"));
        Hit first = hits("sendRichMessage").get(0);
        assertThat(first.contentType()).startsWith("multipart/form-data");
        assertThat(utf8(first)).contains("tg://video?id=stats", "Статистика<br>Загружаем ролик",
                        "attach://stats", "name=\"stats\"; filename=\"stats.mp4\"", "stats-bytes\r\n--")
                .doesNotContain("tg-collage", "clip", "reply_markup");

        var edited = client.updateReview(555, early.messageId(), clip,
                new TelegramClient.RichVideo(early.statsFileId(), null), "<b>Готово</b>", buttons);
        assertThat(edited).isEqualTo(new TelegramClient.RichDelivery(88, "clip_321", "stats_456"));
        assertThat(hits).hasSize(2);
        Hit second = hits("editMessageText").get(0);
        assertThat(second.contentType()).startsWith("multipart/form-data");
        assertThat(utf8(second)).contains("name=\"chat_id\"\r\n\r\n555\r\n", "name=\"message_id\"\r\n\r\n88\r\n",
                        "<tg-collage>", "<b>Готово</b>", "attach://clip", "clip-bytes\r\n--", "stats_456", "ok:73")
                .contains("<tg-collage><video src=\\\"tg://video?id=clip\\\"></video>"
                        + "<video src=\\\"tg://video?id=stats\\\"></video></tg-collage>")
                .doesNotContain("attach://stats", "stats-bytes", "filename=\"stats.mp4\"");
    }

    @Test
    void reviewEditsSingleCachedVideoInItsOwnSlotAndClearsButtons() {
        var stats = new TelegramClient.RichVideo("stats_456", null);
        var clip = new TelegramClient.RichVideo("clip_321", null);
        var buttons = TelegramClient.keyboard(List.of(List.of(TelegramClient.button("Далее", "next:73"))));
        answer("sendRichMessage", Answer.ok(STATS_RESPONSE));
        answer("editMessageText", Answer.ok("{\"message_id\":88}"));
        assertThat(client.sendReviewStats(555, stats, "Сначала статистика", buttons))
                .isEqualTo(new TelegramClient.RichDelivery(88, null, "stats_456"));
        JsonNode sent = hits.get(0).json();
        assertThat(sent.at("/rich_message/media/0/id").asText()).isEqualTo("stats");
        assertThat(sent.at("/reply_markup/inline_keyboard/0/0/callback_data").asText()).isEqualTo("next:73");
        assertThat(client.updateReview(555, 88, null, stats, "Статистика", null))
                .isEqualTo(new TelegramClient.RichDelivery(88, null, "stats_456"));
        assertThat(client.updateReview(555, 88, clip, null, "Ролик", null))
                .isEqualTo(new TelegramClient.RichDelivery(88, "clip_321", null));
        assertThat(hits("editMessageText")).hasSize(2);
        for (int i = 0; i < 2; i++) {
            JsonNode edit = hits("editMessageText").get(i).json();
            String id = i == 0 ? "stats" : "clip";
            assertThat(edit.path("message_id").asLong()).isEqualTo(88);
            assertThat(edit.at("/rich_message/media").size()).isEqualTo(1);
            assertThat(edit.at("/rich_message/media/0/id").asText()).isEqualTo(id);
            assertThat(edit.at("/rich_message/media/0/media/media").asText())
                    .isEqualTo(i == 0 ? stats.fileId() : clip.fileId());
            assertThat(edit.at("/rich_message/html").asText())
                    .startsWith("<video src=\"tg://video?id=" + id + "\"></video><p>").doesNotContain("tg-collage");
            assertThat(edit.at("/reply_markup/inline_keyboard").isArray()).isTrue();
            assertThat(edit.at("/reply_markup/inline_keyboard").size()).isZero();
        }
    }

    @Test
    void reviewDoesNotAssignTheRemainingStatsBlockToAnUploadedClip() throws Exception {
        var clip = new TelegramClient.RichVideo(null, Files.writeString(dir.resolve("clip.mp4"), "clip-bytes"));
        var stats = new TelegramClient.RichVideo("stats_456", null);
        answer("editMessageText", Answer.ok(STATS_RESPONSE));
        assertThat(client.updateReview(555, 88, clip, stats, "Решение", null))
                .isEqualTo(new TelegramClient.RichDelivery(88, null, "stats_456"));
        assertThat(utf8(hits.get(0))).contains("name=\"reply_markup\"\r\n\r\n{\"inline_keyboard\":[]}");
        assertThat(hits).hasSize(1);
    }

    @Test
    void reviewRequiresMediaAndDoesNotRetryUnconfirmedMessageIds() {
        var stats = new TelegramClient.RichVideo("stats_456", null);
        assertThatThrownBy(() -> client.updateReview(555, 88, null, null, "Нет файлов", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.sendReviewStats(555, null, "Нет статистики", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(hits).isEmpty();
        answer("sendRichMessage", Answer.ok("{}"));
        assertThatThrownBy(() -> client.sendReviewStats(555, stats, "Статистика", null))
                .isInstanceOf(TelegramClient.TelegramException.class);
        for (String result : List.of("true", "{\"message_id\":89}", "{\"message_id\":88.5}")) {
            answer("editMessageText", Answer.ok(result));
            assertThatThrownBy(() -> client.updateReview(555, 88, null, stats, "Обновление", null))
                    .isInstanceOf(TelegramClient.TelegramException.class);
        }
        assertThat(hits("sendRichMessage")).hasSize(1);
        assertThat(hits("editMessageText")).hasSize(3);
        assertThat(hits).hasSize(4);
    }

    @Test
    void reviewStreamsTwoPartsWithOneKeyboardAndEditsTheSameCard() throws Exception {
        Path clip = Files.writeString(dir.resolve("first.mp4"), "clip-bytes");
        Path stats = Files.writeString(dir.resolve("second.mp4"), "stats-bytes");
        answer("sendRichMessage", Answer.ok(REVIEW_RESPONSE));
        var buttons = TelegramClient.keyboard(List.of(List.of(TelegramClient.button("Принять", "ok:73"))));
        var result = client.sendReview(555L, new TelegramClient.RichVideo(null, clip),
                new TelegramClient.RichVideo(null, stats), "<b>Кампания</b>\nA &amp; B", buttons);
        assertThat(result).isEqualTo(new TelegramClient.RichDelivery(88L, "clip_321", "stats_456"));
        assertThat(hits).hasSize(1);
        Hit hit = hits("sendRichMessage").get(0);
        assertThat(hit.contentType()).startsWith("multipart/form-data; boundary=----offer");
        assertThat(utf8(hit)).contains("name=\"rich_message\"", "name=\"reply_markup\"", "ok:73",
                "<tg-collage>", "tg://video?id=clip", "tg://video?id=stats", "<b>Кампания</b><br>A &amp; B",
                "attach://clip", "attach://stats", "name=\"clip\"; filename=\"clip.mp4\"", "clip-bytes\r\n--",
                "name=\"stats\"; filename=\"stats.mp4\"", "stats-bytes\r\n--");
        assertThat(client.editReview(555L, result.messageId(), result.videoFileId(), result.statsFileId(),
                "Принято со снижением")).isTrue();
        JsonNode edit = hits("editMessageText").get(0).json();
        assertThat(edit.get("message_id").asLong()).isEqualTo(88);
        assertThat(edit.at("/rich_message/media/0/media/media").asText()).isEqualTo("clip_321");
        assertThat(edit.at("/rich_message/media/1/media/media").asText()).isEqualTo("stats_456");
        assertThat(edit.at("/rich_message/html").asText()).contains("Принято со снижением");
        assertThat(edit.at("/reply_markup/inline_keyboard").isEmpty()).isTrue();
    }

    @Test
    void reviewUsesExistingTelegramFilesAndDoesNotResendIfResponseLacksMedia() throws Exception {
        var video = new TelegramClient.RichVideo("cached", null);
        var stats = new TelegramClient.RichVideo("recording", null);
        answer("sendRichMessage", Answer.ok("{\"message_id\":765}"));
        assertThat(client.sendReview(1, video, stats, "Test", null))
                .isEqualTo(new TelegramClient.RichDelivery(765, "cached", "recording"));
        assertThat(hits.get(0).json().at("/rich_message/media/1/media/media").asText()).isEqualTo("recording");
        var upload = new TelegramClient.RichVideo(null, Files.writeString(dir.resolve("video.mp4"), "bytes"));
        assertThat(client.sendReview(1, video, upload, "Test", null).statsFileId()).isNull();
        assertThat(utf8(hits.get(1))).contains("cached", "attach://stats").doesNotContain("attach://clip");
        assertThat(hits).hasSize(2);
        answer("editMessageText", Answer.error(400, "message not found"));
        assertThat(client.editReview(1, 765, "cached", "recording", "OK")).isFalse();
        answer("sendRichMessage", Answer.error(404, "Not Found"));
        assertThatThrownBy(() -> client.sendReview(1, video, stats, "Test", null))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    @Test
    void sendVideoByIdUsesFileId() {
        client.sendVideoById(555L, "FILE", "подпись", TelegramClient.keyboard(List.of()));
        client.sendVideoById(555L, "FILE2", "без кнопок", null);

        List<Hit> calls = hits("sendVideo");
        assertThat(calls.get(0).json().path("video").asText()).isEqualTo("FILE");
        assertThat(calls.get(0).json().path("supports_streaming").asBoolean()).isTrue();
        assertThat(calls.get(0).json().path("caption").asText()).isEqualTo("подпись");
        assertThat(calls.get(0).json().has("reply_markup")).isTrue();
        assertThat(calls.get(1).json().has("reply_markup")).isFalse();
    }

    @Test
    void editCaptionResults() {
        assertThat(client.editCaption(555L, 9L, "подпись", null)).isTrue();
        assertThat(hits("editMessageCaption").get(0).json().path("reply_markup").path("inline_keyboard").isArray()).isTrue();

        answer("editMessageCaption", Answer.error(400, "Bad Request: message is not modified"));
        assertThat(client.editCaption(555L, 9L, "подпись", TelegramClient.keyboard(List.of()))).isTrue();

        answer("editMessageCaption", Answer.error(400, "Bad Request: message to edit not found"));
        assertThat(client.editCaption(555L, 9L, "подпись", null)).isFalse();
    }

    @Test
    void editMarkupSwallowsErrors() {
        client.editMarkup(555L, 9L, null);
        JsonNode body = hits("editMessageReplyMarkup").get(0).json();
        assertThat(body.path("reply_markup").path("inline_keyboard").size()).isZero();
        assertThat(body.has("text")).isFalse();

        answer("editMessageReplyMarkup", Answer.error(400, "Bad Request: message can't be edited"));
        client.editMarkup(555L, 9L, TelegramClient.keyboard(List.of(List.of(TelegramClient.button("x", "y")))));
        assertThat(hits("editMessageReplyMarkup")).hasSize(2);
    }

    @Test
    void deleteMessageResults() {
        assertThat(client.deleteMessage(555L, 9L)).isTrue();
        assertThat(hits("deleteMessage").get(0).json().path("message_id").asLong()).isEqualTo(9L);

        answer("deleteMessage", Answer.error(400, "Bad Request: message can't be deleted"));
        assertThat(client.deleteMessage(555L, 9L)).isFalse();
    }

    @Test
    void answerCallbackWithAndWithoutText() {
        client.answerCallback("cb1", "Готово");
        client.answerCallback("cb2", null);
        answer("answerCallbackQuery", Answer.error(400, "query is too old"));
        client.answerCallback("cb3", "поздно");

        List<Hit> calls = hits("answerCallbackQuery");
        assertThat(calls).hasSize(3);
        assertThat(calls.get(0).json().path("text").asText()).isEqualTo("Готово");
        assertThat(calls.get(1).json().has("text")).isFalse();
        assertThat(calls.get(1).json().path("callback_query_id").asText()).isEqualTo("cb2");
    }

    // ───────── скачивание ─────────

    @Test
    void downloadFromCloudFilePath() throws Exception {
        answer("getFile", Answer.ok("{\"file_size\":5,\"file_path\":\"videos/file_1.mp4\"}"));
        answers.put("/file/bot" + TOKEN + "/videos/file_1.mp4", i -> new Answer(200, "hello".getBytes(StandardCharsets.UTF_8)));
        Path target = dir.resolve("v.mp4");

        client.download("F1", target, 100);

        assertThat(Files.readString(target)).isEqualTo("hello");
        assertThat(hits("getFile").get(0).json().path("file_id").asText()).isEqualTo("F1");
        assertThat(hits.stream().anyMatch(h -> h.method().equals("GET") && h.path().endsWith("/videos/file_1.mp4"))).isTrue();
    }

    @Test
    void downloadFromLocalServerAbsolutePath() throws Exception {
        answer("getFile", Answer.ok("{\"file_size\":3,\"file_path\":\"/var/lib/telegram-bot-api/x.mp4\"}"));
        answers.put("/var/lib/telegram-bot-api/x.mp4", i -> new Answer(200, "abc".getBytes(StandardCharsets.UTF_8)));
        Path target = dir.resolve("local.mp4");

        client.download("F2", target, 100);

        assertThat(Files.readString(target)).isEqualTo("abc");
    }

    @Test
    void downloadRejectsFileLargerThanLimitBeforeFetching() {
        answer("getFile", Answer.ok("{\"file_size\":500,\"file_path\":\"videos/big.mp4\"}"));

        assertThatThrownBy(() -> client.download("F3", dir.resolve("big.mp4"), 100))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> assertThat(e.getCode()).isEqualTo(413));
        assertThat(hits.stream().noneMatch(h -> h.method().equals("GET"))).isTrue();
    }

    @Test
    void downloadStopsWhenStreamExceedsLimit() {
        answer("getFile", Answer.ok("{\"file_path\":\"videos/liar.mp4\"}"));
        answers.put("/file/bot" + TOKEN + "/videos/liar.mp4", i -> new Answer(200, new byte[300]));

        assertThatThrownBy(() -> client.download("F4", dir.resolve("liar.mp4"), 100))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> assertThat(e.getCode()).isEqualTo(413));
    }

    @Test
    void downloadWithoutFilePathIsBadRequest() {
        answer("getFile", Answer.ok("{\"file_size\":1}"));

        assertThatThrownBy(() -> client.download("F5", dir.resolve("x.mp4"), 100))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> assertThat(e.getCode()).isEqualTo(400));
    }

    @Test
    void downloadHttpErrorCarriesStatus() {
        answer("getFile", Answer.ok("{\"file_path\":\"videos/gone.mp4\"}"));
        answers.put("/file/bot" + TOKEN + "/videos/gone.mp4", i -> new Answer(404, "nope".getBytes(StandardCharsets.UTF_8)));

        assertThatThrownBy(() -> client.download("F6", dir.resolve("gone.mp4"), 100))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    @Test
    void downloadIntoUnwritablePlaceIsTelegramFailure() {
        answer("getFile", Answer.ok("{\"file_path\":\"videos/ok.mp4\"}"));
        answers.put("/file/bot" + TOKEN + "/videos/ok.mp4", i -> new Answer(200, "abc".getBytes(StandardCharsets.UTF_8)));

        assertThatThrownBy(() -> client.download("F7", dir.resolve("no-such-dir").resolve("x.mp4"), 100))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> {
                    assertThat(e.getCode()).isZero();
                    assertThat(e.getMessage()).startsWith("download failed");
                });
    }

    // ───────── отправка файла ─────────

    @Test
    void sendVideoUploadsMultipart() throws Exception {
        config.setCustomEmoji(true);
        answer("sendVideo", Answer.ok("{\"message_id\":42}"));
        Path file = dir.resolve("clip.mp4");
        Files.write(file, "VIDEO-BYTES".getBytes(StandardCharsets.UTF_8));

        JsonNode sent = client.sendVideo(555L, file, "my \"clip\".mp4", "✅ Готово",
                TelegramClient.keyboard(List.of(List.of(TelegramClient.urlButton("Скачать MP4", "https://s/x")))), 10L);

        assertThat(sent.path("message_id").asLong()).isEqualTo(42L);
        Hit hit = hits("sendVideo").get(0);
        assertThat(hit.contentType()).startsWith("multipart/form-data; boundary=----offer");
        String body = utf8(hit);
        assertThat(body)
                .contains("name=\"chat_id\"\r\n\r\n555\r\n")
                .contains("name=\"supports_streaming\"\r\n\r\ntrue\r\n")
                .contains("<tg-emoji emoji-id=\"5774022692642492953\">✅</tg-emoji> Готово")
                .contains("name=\"parse_mode\"\r\n\r\nHTML\r\n")
                .contains("\"url\":\"https://s/x\"")
                .contains("\"message_id\":10")
                .contains("filename=\"my clip.mp4\"")
                .contains("Content-Type: video/mp4\r\n\r\nVIDEO-BYTES\r\n--");
    }

    @Test
    void sendVideoMinimalHasOnlyRequiredFields() throws Exception {
        Path file = dir.resolve("clip.mp4");
        Files.write(file, new byte[]{1, 2, 3});

        client.sendVideo(555L, file, "clip.mp4", null, null, null);

        String body = utf8(hits("sendVideo").get(0));
        assertThat(body).contains("name=\"chat_id\"").doesNotContain("name=\"caption\"")
                .doesNotContain("name=\"reply_markup\"").doesNotContain("name=\"reply_parameters\"");
    }

    @Test
    void sendVideoPlainCaptionWithoutCustomEmoji() throws Exception {
        Path file = dir.resolve("clip.mp4");
        Files.write(file, new byte[]{1});

        client.sendVideo(555L, file, "clip.mp4", "✅ Готово", TelegramClient.keyboard(List.of()), null);

        assertThat(utf8(hits("sendVideo").get(0))).contains("✅ Готово").doesNotContain("tg-emoji");
    }

    @Test
    void sendVideoMissingFileFailsWithoutRequest() {
        assertThatThrownBy(() -> client.sendVideo(555L, dir.resolve("missing.mp4"), "x.mp4", null, null, null))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class,
                        e -> assertThat(e.getMessage()).startsWith("sendVideo failed"));
        assertThat(hits("sendVideo")).isEmpty();
    }

    @Test
    void sendVideoApiErrorIsThrown() throws Exception {
        answer("sendVideo", Answer.error(413, "Request Entity Too Large"));
        Path file = dir.resolve("clip.mp4");
        Files.write(file, new byte[]{1});

        assertThatThrownBy(() -> client.sendVideo(555L, file, "clip.mp4", null, null, null))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class, e -> assertThat(e.getCode()).isEqualTo(413));
    }

    // ───────── разметка ─────────

    @Test
    void markupHelpers() {
        assertThat(TelegramClient.appButton("Студия", "https://x/app"))
                .isEqualTo(Map.of("text", "Студия", "web_app", Map.of("url", "https://x/app")));
        // Telegram принимает мини-приложения только по HTTPS — локально обычная ссылка
        assertThat(TelegramClient.appButton("Студия", "http://localhost/app"))
                .isEqualTo(Map.of("text", "Студия", "url", "http://localhost/app"));
        assertThat(TelegramClient.escape(null)).isEmpty();
        assertThat(TelegramClient.escape("<a & b>")).isEqualTo("&lt;a &amp; b&gt;");
        assertThat(TelegramClient.keyboard(List.of())).containsEntry("inline_keyboard", List.of());
    }

    @Test
    void springConstructorTakesTelegramSection() {
        StudioProperties properties = new StudioProperties();
        properties.getTelegram().setBotToken("");
        assertThat(new TelegramClient(properties, json).enabled()).isFalse();
    }
}
