package ru.trafficmarkering.service.moderation;

import ru.trafficmarkering.service.delivery.DeliveryGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.admin.DigestInviteDTO;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO;
import ru.trafficmarkering.service.admin.ReferralAnalytics;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO;
import ru.trafficmarkering.model.CabinetTab;
import ru.trafficmarkering.repository.DigestRepository;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.admin.VideoAnalyticsService;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;

import static ru.trafficmarkering.service.moderation.DigestPeriod.MOSCOW;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.urlButton;

/** Сводка доступна в личном чате администратора после проверки получателя. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ModerationDigest {
    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryGuard guard = DeliveryGuard.standard();


    static final String CALLBACK = "digest:";
    private static final String PREFIX = "digest_";

    private final ModerationTelegram telegram;
    private final DigestRepository subscriptions;
    private final VideoAnalyticsService analytics;
    private final TrafficLinkService traffic;
    private final ReferralAnalytics referrals;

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
            String label = label(chat, username);
            try {
                boolean ok = secret.matches("[a-f0-9]{32}") && subscriptions.open(hash(secret), chat, label);
                if (!ok) {
                    reply(chat, subscriptions.subscribed(chat)
                            ? "Этот чат уже получает сводку. Новая привязка не создана. Для смены подписки — /digest_off."
                            : "Ссылка устарела или уже использована. Запросите новую в «Аналитике».");
                } else if (subscriptions.subscribed(chat)) {
                    connected(chat);
                } else {
                    reply(chat, "Вернитесь в «Аналитику» и подтвердите получателя <b>" + label + "</b>. "
                            + "После подключения выберите период командой /digest.");
                }
            } catch (DuplicateKeyException e) {
                reply(chat, "Этот чат уже получает сводку. Выберите период командой /digest.");
            }
        } else if ("/digest_off".equals(command)) {
            subscriptions.optOut(chat);
            reply(chat, "В этом чате ежедневная сводка отключена.");
        } else if ("/digest".equals(command)) {
            requestedInChat(chat, argument);
        } else {
            return false;
        }
        return true;
    }

    private static String label(long chat, String username) {
        return username != null && username.matches("[A-Za-z0-9_]{1,32}")
                ? "@" + username + " (ID " + chat + ")" : "Telegram ID " + chat;
    }

    void callback(String id, long chat, String username, String action) {
        telegram.client().answerCallback(id, null);
        if ("connect".equals(action)) {
            try {
                if (subscriptions.subscribed(chat) || subscriptions.connectLinked(chat, label(chat, username))) {
                    connected(chat);
                    return;
                }
            } catch (DuplicateKeyException ignored) {
                // Подключение уже произошло в другой сессии, не переназначаем чат.
            }
            reply(chat, "Проверьте получателя в разделе «Аналитика» на сайте.");
            return;
        }
        requestedInChat(chat, action);
    }

    private void connected(long chat) {
        send(chat, "Сводка подключена. Ежедневно в 10:00 МСК пришлю данные за вчера. "
                + "Чтобы получить отчёт сейчас, выберите период. Отключить — /digest_off.", true, false);
    }

    private void requestedInChat(long chat, String argument) {
        if (!subscriptions.subscribed(chat)) {
            if (subscriptions.linkedAdmin(chat)) {
                send(chat, "Этот Telegram привязан к администратору Offer. Подключить сводку в личном чате? "
                        + "Ежедневные отчёты приходят в 10:00 МСК. Период можно выбрать в любое время.", false, true);
            } else {
                reply(chat, "Подключите этот чат в разделе «Аналитика» на сайте.");
            }
            return;
        }
        LocalDate today = LocalDate.now(MOSCOW);
        DigestPeriod period;
        try {
            period = DigestPeriod.parse(argument, today);
        } catch (IllegalArgumentException e) {
            String sample = new DigestPeriod(today.minusDays(6), today).title().replace(" – ", " ");
            String hint = "custom".equals(argument) ? "" : escape(e.getMessage()) + "\n";
            send(chat, hint + "Отправьте команду с одной датой или диапазоном, например\n<code>/digest "
                    + sample + "</code>\nДо 365 дней включительно по Москве. Сегодняшний день ещё не завершён.", true, false);
            return;
        }
        Summary summary = report(period);
        if (subscriptions.subscribed(chat)) {
            send(chat, summary.text(subscriptions.maySeeFinance(chat)), true, false);
        }
    }

    /** Не принимаем chat_id от клиента. Проверяем владельца и получателя до и после расчёта. */
    public void sendRequested(long owner, LocalDate from, LocalDate to) {
        DigestPeriod period;
        try {
            period = DigestPeriod.checked(from, to, LocalDate.now(MOSCOW));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        if (!telegram.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Бот модерации не подключён.");
        }
        Long chat = subscriptions.recipient(owner).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.CONFLICT, "Сначала подключите сводку в Telegram."));
        Summary summary = report(period);
        if (subscriptions.recipient(owner).filter(chat::equals).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Получатель изменился. Обновите статус подписки.");
        }
        try {
            send(chat, summary.text(subscriptions.maySeeFinance(chat)), true, false);
        } catch (ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Telegram не подтвердил доставку. Проверьте чат с ботом.");
        }
    }

    private void reply(long chat, String text) {
        send(chat, text, false, false);
    }

    private void send(long chat, String text, boolean periods, boolean connect) {
        guard.requireChat(chat);
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        if (connect) {
            rows.add(List.of(button("Подключить сводку", CALLBACK + "connect")));
        }
        if (periods) {
            rows.add(List.of(button("Сегодня", CALLBACK + "today"), button("Вчера", CALLBACK + "yesterday")));
            rows.add(List.of(button("7 дней", CALLBACK + "7"), button("30 дней", CALLBACK + "30"),
                    button("Свои даты", CALLBACK + "custom")));
        }
        if (siteUrl != null && siteUrl.startsWith("https://")) {
            rows.add(List.of(urlButton("Открыть аналитику", siteUrl.replaceAll("/+$", "") + CabinetTab.DASHBOARD.getPath())));
        }
        telegram.client().sendMessage(chat, text, rows.isEmpty() ? null : keyboard(rows), null);
    }

    @Async
    @Scheduled(fixedDelay = 60_000, initialDelayString = "${moderation.initial-delay-ms:30000}")
    public void tick() {
        dispatch(Instant.now());
    }

    /** Если к 10:00 сервер был выключен, отправим сводку при запуске в тот же день. */
    public void dispatch(Instant now) {
        if (guard.restricted() && guard.chats().isEmpty()) return;
        if (!guard.restricted()) subscriptions.cleanup();
        LocalDate today = now.atZone(MOSCOW).toLocalDate();
        Instant cutoff = today.atTime(10, 0).atZone(MOSCOW).toInstant();
        if (now.isBefore(cutoff) || !telegram.enabled()) {
            return;
        }
        LocalDate day = today.minusDays(1);
        List<UUID> due = guard.restricted()
                ? subscriptions.dueForChats(day, cutoff, now, guard.chats())
                : subscriptions.due(day, cutoff, now);
        if (due.isEmpty()) {
            return;
        }
        Summary summary = report(new DigestPeriod(day, day));
        for (UUID id : due) {
            var claimed = guard.restricted()
                    ? subscriptions.claimForChats(id, day, cutoff, now, guard.chats())
                    : subscriptions.claim(id, day, cutoff, now);
            claimed.ifPresent(chat -> {
                try {
                    send(chat, summary.text(subscriptions.maySeeFinance(chat)), true, false);
                    subscriptions.sent(id, day);
                } catch (RuntimeException e) {
                    if (guard.restricted()
                            && e instanceof ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException te
                            && te.getCode() > 0) {
                        subscriptions.retryRefused(id, day, now);
                    }
                    // Без имён, токенов, адресов и содержимого сводки в логах.
                    log.warn("Не удалось доставить ежедневную сводку за {} ({})", day, e.getClass().getSimpleName());
                }
            });
        }
    }

    record Summary(String common, ReferralAnalyticsDTO report) {
        String text(boolean finance) {
            var total = report.total();
            StringBuilder result = new StringBuilder(common)
                    .append("\n\n<b>Партнёрская программа</b>\nРегистраций ").append(total.registered())
                    .append(" · Первых действий ").append(total.activated())
                    .append("\nПринесли доход ").append(total.rewardedPeople())
                    .append(" · Начислений ").append(total.rewards());
            long creators = report.roles().stream().filter(row -> "CREATOR".equals(row.referralRole()))
                    .mapToLong(row -> row.counts().activated()).sum();
            result.append("\nПервый ролик с начислением · ").append(creators)
                    .append("\nПервое пополнение · ").append(total.activated() - creators);
            if (finance) {
                var money = total.money();
                result.append("\nКомиссия по начислениям ").append(usd(money.commissionKopecks()))
                        .append(" · Партнёрам ").append(usd(money.rewardKopecks()))
                        .append(" · Остаток Offer ").append(usd(money.netKopecks()));
            }
            return result.append("\n\n/digest — за вчера · /digest_off — отключить").toString();
        }

        private static String usd(long cents) {
            return BigDecimal.valueOf(cents, 2).toPlainString().replace('.', ',') + " $";
        }
    }

    private Summary report(DigestPeriod period) {
        Instant from = period.start();
        Instant to = period.end();
        Instant now = Instant.now();
        boolean current = period.last().equals(now.atZone(MOSCOW).toLocalDate());
        if (current) {
            to = now;
        }
        String common = format(period, analytics.summary(from, to, MOSCOW), traffic.countVisits(from, to))
                + (current ? "\n<i>Сегодня данные за неполный день.</i>" : "");
        return new Summary(common, referrals.summary(from, to));
    }

    static String format(LocalDate day, VideoAnalyticsDTO data, long visits) {
        return format(new DigestPeriod(day, day), data, visits);
    }

    private static String format(DigestPeriod period, VideoAnalyticsDTO data, long visits) {
        String span = period.first().equals(period.last()) ? "за день" : "за период";
        var n = NumberFormat.getIntegerInstance(Locale.forLanguageTag("ru-RU"));
        var total = data.total();
        StringBuilder text = new StringBuilder("📊 <b>Offer · ")
                .append(period.title()).append(" · МСК</b>\n")
                .append("Переходов по ссылкам ").append(span).append(" — ").append(n.format(visits))
                .append("\n\n<b>Ролики ").append(span).append("</b>\nПодано ").append(n.format(total.submitted()))
                .append(" · Авторов ").append(n.format(total.creators())).append("\n")
                .append("Одобрено ").append(n.format(total.approved()))
                .append(", из них со снижением ").append(n.format(total.reduced()))
                .append("\nОтклонено ").append(n.format(total.rejected()))
                .append(" · На проверке ").append(n.format(total.pending()))
                .append("\nПросмотры ").append(n.format(total.views()))
                .append(", у одобренных ").append(n.format(total.approvedViews()))
                .append("\n<i>Статусы и просмотры на момент отчёта.</i>")
                .append("\n\n<b>Активных привязок сейчас</b> · ").append(n.format(data.activeAccounts()))
                .append("\nИз них новых ").append(span).append(" — ").append(n.format(data.newAccounts()));
        for (var row : data.platforms()) {
            text.append("\n").append(row.platform().getDescription()).append(" · ")
                    .append(n.format(row.activeAccounts())).append(" акк. · ")
                    .append(n.format(row.metrics().submitted())).append(" видео · ")
                    .append(n.format(row.metrics().views())).append(" просм.");
        }
        text.append("\n\n<b>Офферы</b> · Активно сейчас ").append(n.format(data.activeCampaigns()));
        if (total.submitted() > 0) {
            text.append("\nБольше всего заявок ").append(span);
            data.campaigns().stream().filter(c -> c.metrics().submitted() > 0).limit(5).forEach(c ->
                    text.append("\n").append(escape(shortTitle(c.title()))).append(" · ")
                            .append(n.format(c.metrics().submitted())).append(" видео · ")
                            .append(n.format(c.metrics().views())).append(" просм."));
        }
        return text.toString();
    }

    private static String shortTitle(String title) {
        String clean = title == null ? "" : title.replaceAll("\\s+", " ").strip();
        if (clean.isBlank()) {
            return "Без названия";
        }
        return clean.codePointCount(0, clean.length()) <= 48 ? clean : clean.substring(0, clean.offsetByCodePoints(0, 47)) + "…";
    }
}
