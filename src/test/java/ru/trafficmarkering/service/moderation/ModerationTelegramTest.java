package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.service.studio.telegram.TelegramEmojiPack;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class ModerationTelegramTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    /** Вызванные методы Bot API по порядку и тело каждого */
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final Map<String, JsonNode> bodies = new ConcurrentHashMap<>();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static String webhook(String own, String studio, String back) {
        ModerationProperties moderation = new ModerationProperties();
        moderation.getTelegram().setWebhookBaseUrl(own);
        StudioProperties studioProperties = new StudioProperties();
        studioProperties.getTelegram().setWebhookBaseUrl(studio);
        return new ModerationTelegram(moderation, studioProperties, new ObjectMapper(), back, null).webhookUrl();
    }

    /**
     * Локальный «Bot API» на 127.0.0.1. В адресе оставлен api.telegram.org, чтобы клиент считал его облаком
     * и не ходил разлогиниваться в настоящий Telegram.
     */
    private ModerationProperties fakeBotApi(boolean ok) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = path.substring(path.lastIndexOf('/') + 1);
            calls.add(method);
            bodies.put(method, JSON.readTree(exchange.getRequestBody()));
            String result = method.equals("getMe") ? "{\"username\":\"offer_mod_bot\"}" : "true";
            byte[] body = (ok ? "{\"ok\":true,\"result\":" + result + "}"
                    : "{\"ok\":false,\"error_code\":401,\"description\":\"Unauthorized\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        ModerationProperties properties = new ModerationProperties();
        properties.getTelegram().setBotToken("123:ABC");
        properties.getTelegram().setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/api.telegram.org");
        properties.getTelegram().setWebhookBaseUrl("https://moderation.example/");
        return properties;
    }

    private static ModerationTelegram telegram(ModerationProperties properties, TelegramEmojiPack pack) {
        return new ModerationTelegram(properties, new StudioProperties(), JSON, "https://back.example", pack);
    }

    @Test
    void premiumEmojiOnLikeStudioBot() {
        org.junit.jupiter.api.Assertions.assertTrue(new ModerationProperties().getTelegram().isCustomEmoji());
    }

    @Test
    void ownBaseUrlWins() {
        assertEquals("https://own.example/api/telegram/moderation/webhook",
                webhook("https://own.example/", "https://studio.example", "https://back.example"));
    }

    @Test
    void fallsBackToStudioBotAddressThenBackUrl() {
        assertEquals("https://offernow.up.railway.app/api/telegram/moderation/webhook",
                webhook("", "https://offernow.up.railway.app", "https://dev.getoffer.now"));
        assertEquals("https://back.example/api/telegram/moderation/webhook", webhook("", "", "https://back.example"));
        assertEquals("https://back.example/api/telegram/moderation/webhook", webhook(null, null, "https://back.example"));
    }

    @Test
    void registersWebhookCommandsAndLoadsEmojiPack() throws IOException {
        ModerationProperties properties = fakeBotApi(true);
        TelegramEmojiPack pack = mock(TelegramEmojiPack.class);
        ModerationTelegram telegram = telegram(properties, pack);

        telegram.register();

        assertThat(calls).containsExactly("setWebhook", "setMyCommands", "getMe");
        JsonNode webhook = bodies.get("setWebhook");
        assertThat(webhook.path("url").asText()).isEqualTo("https://moderation.example/api/telegram/moderation/webhook");
        assertThat(webhook.path("secret_token").asText()).isEqualTo(telegram.webhookSecret());
        assertThat(webhook.path("allowed_updates").toString()).isEqualTo("[\"message\",\"callback_query\"]");
        assertThat(bodies.get("setMyCommands").path("commands").findValuesAsText("command"))
                .containsExactly("start", "session", "revision", "payouts", "hours", "on", "off", "stats", "digest", "digest_off", "help");
        assertThat(telegram.username()).isEqualTo("offer_mod_bot");
        verify(pack).loadWith(telegram.client());
    }

    @Test
    void premiumEmojiOffSkipsEmojiPack() throws IOException {
        ModerationProperties properties = fakeBotApi(true);
        properties.getTelegram().setCustomEmoji(false);
        TelegramEmojiPack pack = mock(TelegramEmojiPack.class);

        telegram(properties, pack).register();

        assertThat(calls).contains("getMe");
        verify(pack, never()).loadWith(any());
    }

    @Test
    void registerErrorIsLoggedNotThrown() throws IOException {
        ModerationProperties properties = fakeBotApi(false);
        ModerationTelegram telegram = telegram(properties, null);

        telegram.register();

        assertThat(calls).containsExactly("setWebhook");
        // getMe тоже отвечает ошибкой — ника нет, но и исключения нет
        assertThat(telegram.username()).isNull();
        assertThat(calls).containsExactly("setWebhook", "getMe");
    }

    @Test
    void registerSkippedWithoutTokenFlagOrHttps() throws IOException {
        telegram(new ModerationProperties(), null).register();

        ModerationProperties noRegister = fakeBotApi(true);
        noRegister.getTelegram().setRegisterWebhook(false);
        telegram(noRegister, null).register();

        ModerationProperties plainHttp = new ModerationProperties();
        plainHttp.getTelegram().setBotToken("123:ABC");
        plainHttp.getTelegram().setApiUrl(noRegister.getTelegram().getApiUrl());
        plainHttp.getTelegram().setWebhookBaseUrl("http://moderation.example");
        telegram(plainHttp, null).register();

        assertThat(calls).isEmpty();
    }

    @Test
    void usernameFromConfigOrNullWhenDisabled() {
        ModerationProperties disabled = new ModerationProperties();
        disabled.getTelegram().setBotUsername("offer_mod_bot");
        assertThat(telegram(disabled, null).enabled()).isFalse();
        assertThat(telegram(disabled, null).username()).isNull();

        ModerationProperties configured = new ModerationProperties();
        configured.getTelegram().setBotToken("123:ABC");
        configured.getTelegram().setBotUsername(" @offer_mod_bot ");
        assertThat(telegram(configured, null).username()).isEqualTo("offer_mod_bot");
    }

    @Test
    void webhookSecretConfiguredOrDerivedFromToken() {
        ModerationProperties configured = new ModerationProperties();
        configured.getTelegram().setWebhookSecret(" s3cret ");
        assertThat(telegram(configured, null).webhookSecret()).isEqualTo("s3cret");

        ModerationProperties first = new ModerationProperties();
        first.getTelegram().setBotToken("123:ABC");
        ModerationProperties second = new ModerationProperties();
        second.getTelegram().setBotToken("456:DEF");
        String secret = telegram(first, null).webhookSecret();
        assertThat(secret).hasSize(48).matches("[0-9a-f]+");
        assertThat(telegram(first, null).webhookSecret()).isEqualTo(secret);
        assertThat(telegram(second, null).webhookSecret()).isNotEqualTo(secret);
    }
}
