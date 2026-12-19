package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.admin.DigestInviteDTO;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO;
import ru.trafficmarkering.model.CabinetTab;
import ru.trafficmarkering.repository.DigestRepository;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.admin.VideoAnalyticsService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.urlButton;

/** Сводка доступна только в личном чате, который администратор подтвердил на сайте. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ModerationDigest {

    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final String PREFIX = "digest_";

    private final ModerationTelegram telegram;
    private final DigestRepository subscriptions;
    private final VideoAnalyticsService analytics;
    private final TrafficLinkService traffic;

    @Value("${studio.site-url}")
    private String siteUrl;

    public DigestInviteDTO invite(long owner) {
        String username = telegram.username();
        if (username == null || username.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Бот модерации не подключён.");
        }
        String secret = UUID.randomUUID().toString().replace("-", "");
        Instant until = Instant.now().truncatedTo(ChronoUnit.MILLIS).plus(10, ChronoUnit.MINUTES);
        if (!subscriptions.invite(owner, hash(secret), until)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сводка уже подключена. Сначала отключите её.");
        }
        return new DigestInviteDTO("https://t.me/" + username + "?start=" + PREFIX + secret, until);
    }

    private static byte[] hash(String secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Обычные команды модератора, ответы на запросы причины и /start без приглашения проходят дальше. */
    boolean handle(long chat, String username, String command, String argument) {
        if ("/start".equals(command) && argument.startsWith(PREFIX)) {
            String secret = argument.substring(PREFIX.length());
            String label = username != null && username.matches("[A-Za-z0-9_]{1,32}")
                    ? "@" + username + " (ID " + chat + ")" : "Telegram ID " + chat;
            boolean ok = secret.matches("[a-f0-9]{32}") && subscriptions.open(hash(secret), chat, label);
            reply(chat, ok ? "Вернитесь в «Аналитику» и подтвердите получателя <b>" + label + "</b>. "
                    + "Сводка придёт в 10:00 МСК. Проверить после подключения — /digest. Отменить — /digest_off."
                    : "Ссылка устарела или уже использована. Запросите новую в «Аналитике».");
        } else if ("/digest_off".equals(command)) {
            subscriptions.optOut(chat);
            reply(chat, "В этом чате ежедневная сводка отключена.");
        } else if ("/digest".equals(command)) {
            if (subscriptions.subscribed(chat)) {
                String text = report(LocalDate.now(MOSCOW).minusDays(1));
                if (subscriptions.subscribed(chat)) {
                    reply(chat, text);
                }
            } else {
                reply(chat, "Подключите этот чат в разделе «Аналитика» на сайте.");
            }
        } else {
            return false;
        }
        return true;
    }

    private void reply(long chat, String text) {
        Object button = siteUrl != null && siteUrl.startsWith("https://")
                ? keyboard(List.of(List.of(urlButton("Открыть аналитику",
                siteUrl.replaceAll("/+$", "") + CabinetTab.DASHBOARD.getPath())))) : null;
        telegram.client().sendMessage(chat, text, button, null);
    }

    @Async
    @Scheduled(fixedDelay = 60_000, initialDelayString = "${moderation.initial-delay-ms:30000}")
    public void tick() {
        dispatch(Instant.now());
    }

    /** Если к 10:00 сервер был выключен, отправим сводку при запуске в тот же день. */
    public void dispatch(Instant now) {
        subscriptions.cleanup();
        LocalDate today = now.atZone(MOSCOW).toLocalDate();
        Instant cutoff = today.atTime(10, 0).atZone(MOSCOW).toInstant();
        if (now.isBefore(cutoff) || !telegram.enabled()) {
            return;
        }
        LocalDate day = today.minusDays(1);
        List<UUID> due = subscriptions.due(day, cutoff, now);
        if (due.isEmpty()) {
            return;
        }
        String text = report(day);
        for (UUID id : due) {
            subscriptions.claim(id, day, cutoff, now).ifPresent(chat -> {
                try {
                    reply(chat, text);
                    subscriptions.sent(id, day);
                } catch (RuntimeException e) {
                    // Без имён, токенов, адресов и содержимого сводки в логах.
                    log.warn("Не удалось доставить ежедневную сводку за {} ({})", day, e.getClass().getSimpleName());
                }
            });
        }
    }

    private String report(LocalDate day) {
        Instant from = day.atStartOfDay(MOSCOW).toInstant();
        Instant to = day.plusDays(1).atStartOfDay(MOSCOW).toInstant();
        return format(day, analytics.summary(from, to, MOSCOW), traffic.countVisits(from, to));
    }

    static String format(LocalDate day, VideoAnalyticsDTO data, long visits) {
        var n = NumberFormat.getIntegerInstance(Locale.forLanguageTag("ru-RU"));
        var total = data.total();
        StringBuilder text = new StringBuilder("📊 <b>Offer · ")
                .append(day.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))).append(" · МСК</b>\n")
                .append("Переходов по ссылкам за день — ").append(n.format(visits))
                .append("\n\n<b>Ролики за день</b>\nПодано ").append(n.format(total.submitted()))
                .append(" · Авторов ").append(n.format(total.creators())).append("\n")
                .append("Одобрено ").append(n.format(total.approved()))
                .append(", из них со снижением ").append(n.format(total.reduced()))
                .append("\nОтклонено ").append(n.format(total.rejected()))
                .append(" · На проверке ").append(n.format(total.pending()))
                .append("\nПросмотры ").append(n.format(total.views()))
                .append(", у одобренных ").append(n.format(total.approvedViews()))
                .append("\n<i>Статусы и просмотры на момент отчёта.</i>")
                .append("\n\n<b>Активных привязок сейчас</b> · ").append(n.format(data.activeAccounts()))
                .append("\nИз них новых за день — ").append(n.format(data.newAccounts()));
        for (var row : data.platforms()) {
            text.append("\n").append(row.platform().getDescription()).append(" · ")
                    .append(n.format(row.activeAccounts())).append(" акк. · ")
                    .append(n.format(row.metrics().submitted())).append(" видео · ")
                    .append(n.format(row.metrics().views())).append(" просм.");
        }
        text.append("\n\n<b>Офферы</b> · Активно сейчас ").append(n.format(data.activeCampaigns()));
        if (total.submitted() > 0) {
            text.append("\nБольше всего заявок за день");
            data.campaigns().stream().filter(c -> c.metrics().submitted() > 0).limit(5).forEach(c ->
                    text.append("\n").append(escape(shortTitle(c.title()))).append(" · ")
                            .append(n.format(c.metrics().submitted())).append(" видео · ")
                            .append(n.format(c.metrics().views())).append(" просм."));
        }
        return text.append("\n\n/digest — за вчера · /digest_off — отключить").toString();
    }

    private static String shortTitle(String title) {
        String clean = title == null ? "" : title.replaceAll("\\s+", " ").strip();
        if (clean.isBlank()) {
            return "Без названия";
        }
        return clean.codePointCount(0, clean.length()) <= 48 ? clean : clean.substring(0, clean.offsetByCodePoints(0, 47)) + "…";
    }
}
