package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.StudioProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Бот студии: имя, секрет вебхука и регистрация вебхука при старте.
 * Обновления Telegram приходят POST-запросами на /api/telegram/webhook — без long-polling.
 */
@Slf4j
@Component
public class StudioBotInfo {
    @Autowired private DeliveryGuard guard = DeliveryGuard.standard();

    public static final String WEBHOOK_PATH = "/api/telegram/webhook";

    private final StudioProperties.Telegram config;
    private final TelegramClient client;
    private final String backUrl;
    private final String siteUrl;
    private volatile String username;

    public StudioBotInfo(StudioProperties properties, TelegramClient client, @Value("${url.back}") String backUrl,
                         @Value("${studio.site-url}") String siteUrl) {
        this.config = properties.getTelegram();
        this.client = client;
        this.backUrl = backUrl;
        this.siteUrl = siteUrl == null ? "" : siteUrl.replaceAll("/+$", "");
        String configured = config.getBotUsername();
        this.username = configured == null || configured.isBlank() ? null : configured.replace("@", "").strip();
    }

    public boolean enabled() {
        return guard.restricted() ? client.enabled() : config.enabled();
    }

    /** Для ссылок в отчёте используем только известное имя, не вызывая Telegram при чтении статистики. */
    public String knownUsername() {
        return enabled() ? username : null;
    }

    /** Имя бота без @; null — бот не настроен */
    public String username() {
        if (!enabled()) {
            return null;
        }
        if (username == null) {
            try {
                username = client.call("getMe", Map.of()).path("username").asText(null);
            } catch (RuntimeException e) {
                log.warn("Telegram getMe: {}", e.getMessage());
            }
        }
        return username;
    }

    /** Секрет из настроек либо производный от токена (стабилен между перезапусками) */
    public String webhookSecret() {
        String secret = config.getWebhookSecret();
        if (secret != null && !secret.isBlank()) {
            return secret.strip();
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("offer-studio-webhook:" + config.getBotToken()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 48);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    boolean hasDevelopmentSite() {
        return "https://offernow.up.railway.app".equals(siteUrl);
    }

    public String webhookUrl() {
        String base = config.getWebhookBaseUrl();
        if (base == null || base.isBlank()) {
            base = backUrl;
        }
        return base.replaceAll("/+$", "") + WEBHOOK_PATH;
    }

    @Async
    @EventListener(ApplicationReadyEvent.class)
    public void register() {
        if (guard.restricted()) return; // coordinated by TestTelegramStartup
        if (!enabled() || !config.isRegisterWebhook()) {
            log.info("Видео-студия: Telegram-бот выключен (нет STUDIO_TELEGRAM_BOT_TOKEN)");
            return;
        }
        String url = webhookUrl();
        if (!url.startsWith("https://")) {
            log.warn("Видео-студия: вебхук Telegram требует HTTPS, адрес {} пропущен", url);
            return;
        }
        try {
            if (config.localServer()) {
                client.logOutFromCloud();
            }
            client.call("setWebhook", Map.of(
                    "url", url,
                    "secret_token", webhookSecret(),
                    "allowed_updates", List.of("message", "callback_query"),
                    "max_connections", 20));
            client.call("setMyCommands", Map.of("commands", List.of(
                    Map.of("command", "start", "description", "Начать"),
                    Map.of("command", "login", "description", "Войти на сайт или создать аккаунт"),
                    Map.of("command", "brands", "description", "Бренд-аккаунты · готовый контент"),
                    Map.of("command", "jobs", "description", "Очередь и прогресс"),
                    Map.of("command", "latest", "description", "Последний готовый ролик"),
                    Map.of("command", "history", "description", "История роликов"),
                    Map.of("command", "templates", "description", "Автошаблон для новых видео"),
                    Map.of("command", "cancel", "description", "Снять ожидающее видео"),
                    Map.of("command", "account", "description", "Привязка к кабинету"),
                    Map.of("command", "help", "description", "Как пользоваться"))));
            if (siteUrl.startsWith("https://")) {
                // Кнопка слева от поля ввода открывает сайт мини-приложением, вход — по initData
                client.call("setChatMenuButton", Map.of("menu_button", Map.of(
                        "type", "web_app", "text", "Offer", "web_app", Map.of("url", siteUrl + "/app"))));
            }
            JsonNode me = client.call("getMe", Map.of());
            username = me.path("username").asText(username);
            log.info("Видео-студия: вебхук Telegram @{} → {}", username, url);
        } catch (RuntimeException e) {
            log.error("Видео-студия: не удалось зарегистрировать вебхук Telegram: {}", e.getMessage());
        }
    }
}
