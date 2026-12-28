package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.brand.bot.BrandBot;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.repository.TrafficRegistrationStore;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService.BotStep;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService.TgUser;
import ru.trafficmarkering.service.auth.telegram.TelegramIdentity;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.auth.telegram.TelegramLinkedEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.appButton;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.urlButton;

/**
 * Вход и регистрация на сайте через бота: экраны и кнопки. Логика — в {@link TelegramAuthService}.
 * Кнопки: «au:&lt;id&gt;:&lt;действие&gt;» и «al» — новая ссылка для входа на сайт.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TelegramAuthBot {
    @Autowired private DeliveryGuard guard = DeliveryGuard.standard();

    static final String CALLBACK_PREFIX = "au:";
    static final String LOGIN_CALLBACK = "al";
    static final String SOURCE_CALLBACK = "src:";
    private static final String ALLOW_SOURCE = SOURCE_CALLBACK + "yes:";
    private static final String SKIP_SOURCE = SOURCE_CALLBACK + "no";

    private final TelegramClient client;
    private final TelegramAuthService auth;
    @Value("${studio.site-url:}")
    private String siteUrl;

    static TgUser tgUser(JsonNode from) {
        return new TgUser(from.path("id").asLong(), from.path("username").asText(null),
                from.path("first_name").asText(null), from.path("last_name").asText(null));
    }

    /** /start auth_&lt;id&gt; — человек нажал «Войти через Telegram» на сайте */
    void openFromSite(long chatId, JsonNode from, String argument) {
        String id = argument.substring(TelegramAuthService.START_PREFIX.length());
        render(chatId, null, auth.openFromSite(id, tgUser(from)), true);
    }

    /** До выбора в БД есть только анонимный переход. Запись авторизации создаётся после ответа. */
    void askSourceConsent(long chatId, UUID eventId) {
        String consentUrl = escape(siteUrl == null ? "" : siteUrl.replaceAll("/+$", "")) + "/info/consent";
        send(chatId, null, "<b>Добро пожаловать в Offer!</b>\n\n"
                        + "Можно связать новую регистрацию и дальнейшие действия в Offer с этой ссылкой? "
                        + "Так мы узнаем, откуда приходят активные креаторы и рекламодатели.\n\n"
                        + "Выбор не влияет на доступ к Offer. <a href=\"" + consentUrl + "\">Подробнее о согласии</a>",
                keyboard(List.of(List.of(button("Разрешить аналитику", ALLOW_SOURCE + eventId)),
                        List.of(button("Продолжить без аналитики", SKIP_SOURCE)))));
    }

    void onSourceCallback(String callbackId, String data, JsonNode from, JsonNode message) {
        long chatId = message.path("chat").path("id").asLong();
        long messageId = message.path("message_id").asLong();
        UUID eventId = data.startsWith(ALLOW_SOURCE)
                ? TrafficRegistrationStore.parseEvent(data.substring(ALLOW_SOURCE.length())) : null;
        // Telegram предупреждает, что клиент может прислать произвольные callback_data.
        if (chatId <= 0 || messageId <= 0 || chatId != from.path("id").asLong()
                || (eventId == null && !SKIP_SOURCE.equals(data))
                || !"private".equals(message.path("chat").path("type").asText())
                || !message.path("reply_markup").findValuesAsText("callback_data").contains(data)) {
            client.answerCallback(callbackId, "Кнопка устарела. Отправьте /login");
            return;
        }
        client.answerCallback(callbackId, null);
        if (eventId != null) {
            render(chatId, messageId, auth.openFromBot(tgUser(from), null, eventId), false);
        } else {
            login(chatId, from, messageId);
        }
    }

    /** /login, кнопка «Войти на сайт» или любое сообщение от непривязанного Telegram */
    void login(long chatId, JsonNode from, Long editMessageId) {
        login(chatId, from, editMessageId, null);
    }

    /** role — роль из ссылки t.me/bot?start=creator|customer, приветствие и кнопка под неё */
    void login(long chatId, JsonNode from, Long editMessageId, Role role) {
        render(chatId, editMessageId, auth.openFromBot(tgUser(from), role), false);
    }

    /**
     * Роль из параметра /start: ссылки t.me/bot?start=creator и ?start=customer.
     * null — параметра нет или он не про роль.
     */
    static Role startRole(String argument) {
        if (argument == null) {
            return null;
        }
        return switch (argument.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "creator", "creators", "cr" -> Role.CREATOR;
            case "customer", "customers", "advertiser", "client", "cu" -> Role.CUSTOMER;
            default -> null;
        };
    }

    /** @return true — кнопка входа, обработана */
    boolean onCallback(String callbackId, String data, JsonNode from, long chatId, Long messageId) {
        if (LOGIN_CALLBACK.equals(data)) {
            client.answerCallback(callbackId, null);
            login(chatId, from, null);
            return true;
        }
        if (!data.startsWith(CALLBACK_PREFIX)) {
            return false;
        }
        String[] parts = data.split(":");
        if (parts.length != 3) {
            client.answerCallback(callbackId, null);
            return true;
        }
        BotStep step;
        try {
            step = auth.decide(parts[1], parts[2], tgUser(from));
        } catch (ResponseStatusException e) {
            client.answerCallback(callbackId, null);
            send(chatId, messageId, escape(e.getReason()), null);
            return true;
        }
        if (step.step() == TelegramAuthService.Step.FOREIGN) {
            client.answerCallback(callbackId, "Эта кнопка для другого аккаунта Telegram");
            return true;
        }
        client.answerCallback(callbackId, null);
        render(chatId, messageId, step, true);
        return true;
    }

    /** После входа по почте на сайте: в чат приходит «готово», чтобы было понятно, что делать дальше */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onLinked(TelegramLinkedEvent event) {
        send(event.telegramId(), null, "✅ <b>Готово — вы вошли на сайт</b>\n\n"
                + "Аккаунт: <b>" + escape(event.name()) + "</b>"
                + (event.email() != null ? " (" + escape(event.email()) + ")" : "") + "\n"
                + "Этот Telegram теперь привязан к нему. Дальше:\n"
                + "• «Открыть Offer» — кабинет прямо в Telegram, без входа;\n"
                + "• на сайте нажимайте «Войти через Telegram» — почта и код больше не нужны;\n"
                + "• или отправьте здесь /login — пришлю ссылку для входа;\n"
                + (event.creator() ? "• пришлите сюда ролик — смонтирую видео."
                : "• сюда будут приходить уведомления о новых роликах по вашим кампаниям."),
                keyboard(List.of(List.of(appButton("📱 Открыть Offer", appUrl())),
                        List.of(BrandBot.menuButton()),
                        List.of(button("🔐 Войти в браузере", LOGIN_CALLBACK)))));
    }

    private String appUrl() {
        return (siteUrl == null ? "" : siteUrl.replaceAll("/+$", "")) + "/app";
    }

    private void render(long chatId, Long messageId, BotStep step, boolean fromSite) {
        switch (step.step()) {
            case EXPIRED -> send(chatId, messageId, "Ссылка для входа устарела или уже использована.\n\n"
                    + "Нажмите «Войти через Telegram» на сайте ещё раз или отправьте /login — пришлю новую ссылку.", null);
            case CANCELLED -> send(chatId, messageId,
                    "Вход отменён. Если входили не вы — ничего делать не нужно, аккаунт в безопасности.", null);
            case CONFIRM_LOGIN -> send(chatId, messageId, "🔐 <b>Вход на сайт Offer</b>\n\n"
                    + "Аккаунт: <b>" + escape(step.user().getName()) + "</b>" + account(step.user()) + "\n"
                    + (step.clientInfo() != null ? "Устройство: " + escape(step.clientInfo()) + "\n" : "")
                    + "\nЕсли вы не нажимали «Войти через Telegram» на сайте — нажмите «Это не я».",
                    keyboard(List.of(List.of(button("✅ Войти", cb(step, "ok")), button("Это не я", cb(step, "no"))))));
            case CHOOSE_ACCOUNT -> send(chatId, messageId, chooseText(step), chooseMarkup(step, fromSite));
            case SITE_LOGGED_IN -> send(chatId, messageId, "✅ Готово — вы вошли на сайт как <b>"
                    + escape(step.user().getName()) + "</b>. Вернитесь во вкладку браузера.\n\n"
                    + (ru.trafficmarkering.service.studio.StudioService.allowed(step.user())
                    ? "Здесь же можно монтировать видео: пришлите ролик."
                    : "Сюда будут приходить уведомления о роликах по вашим кампаниям."), null);
            case SITE_USE_EMAIL -> send(chatId, messageId, "Telegram подтверждён.\n\n"
                    + "Вернитесь на сайт и войдите по почте — после входа этот Telegram привяжется к вашему аккаунту, "
                    + "и дальше можно будет входить через него.", null);
            case LOGIN_LINK -> send(chatId, messageId, "👋 Вы вошли как <b>" + escape(step.user().getName()) + "</b>"
                    + account(step.user()) + ".\n\n"
                    + "«Открыть Offer» — кабинет прямо в Telegram, входить не нужно.\n"
                    + "«Войти в браузере» — одноразовая ссылка на 10 минут, никому её не пересылайте. Новая — по /login.",
                    keyboard(List.of(List.of(appButton("📱 Открыть Offer", appUrl())),
                            List.of(BrandBot.menuButton()),
                            List.of(urlButton("🔐 Войти в браузере", step.url())))));
            case EMAIL_LINK -> send(chatId, messageId, "Откройте сайт и войдите по почте — Telegram привяжется "
                    + "к вашему аккаунту. Ссылка действует 30 минут.",
                    keyboard(List.of(List.of(urlButton("Войти по почте", step.url())))));
            default -> {
            }
        }
    }

    private static String chooseText(BotStep step) {
        if (step.presetRole() != null) {
            return roleGreeting(step.presetRole())
                    + "Создайте аккаунт одной кнопкой — он будет привязан к этому Telegram, почта и пароль не нужны. "
                    + "Почту можно добавить потом в профиле.\n\n"
                    + "Уже есть аккаунт Offer с почтой? Нажмите «У меня есть аккаунт» — войдёте по почте, "
                    + "и Telegram привяжется к нему, второй аккаунт не появится.";
        }
        return "<b>Offer</b> — реклама у креаторов и монтаж видео.\n\n"
                + "Этот Telegram ещё не привязан к аккаунту.\n"
                + "• Уже есть аккаунт с почтой — нажмите «У меня есть аккаунт»: войдёте по почте, "
                + "и Telegram привяжется к нему.\n"
                + "• Впервые здесь — создайте аккаунт одной кнопкой, почта не нужна.";
    }

    private static Map<String, Object> chooseMarkup(BotStep step, boolean fromSite) {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        if (step.presetRole() != null) {
            rows.add(List.of(button("✅ Создать аккаунт", cb(step, step.presetRole() == Role.CUSTOMER ? "cu" : "cr"))));
        } else {
            rows.add(List.of(button("Я креатор — создать", cb(step, "cr"))));
            rows.add(List.of(button("Я рекламодатель — создать", cb(step, "cu"))));
        }
        rows.add(List.of(button("У меня есть аккаунт", cb(step, "have"))));
        if (fromSite) {
            rows.add(List.of(button("Отмена", cb(step, "no"))));
        }
        return keyboard(rows);
    }

    private static String account(User user) {
        return TelegramIdentity.telegramOnly(user) ? "" : " (" + escape(user.getUsername()) + ")";
    }

    private static String roleGreeting(Role role) {
        if (role == Role.CUSTOMER) {
            return "👋 <b>Здравствуйте! Это Offer для рекламодателей</b>\n\n"
                    + "Запускайте рекламу у креаторов: создаёте кампанию, креаторы снимают и публикуют ролики, "
                    + "а сюда приходят уведомления о новых роликах и всём, что требует вашего решения.\n\n";
        }
        return "👋 <b>Привет, креатор! Это Offer</b>\n\n"
                + "Здесь вы берёте рекламные кампании, снимаете ролики и зарабатываете на них. "
                + "А ещё бот монтирует видео: пришлите ролик — сделает вертикальный формат, сожмёт или наложит шаблон.\n\n";
    }

    private static String cb(BotStep step, String action) {
        return CALLBACK_PREFIX + step.authId() + ":" + action;
    }

    private void send(long chatId, Long messageId, String html, Object markup) {
        try {
            if (messageId != null) {
                client.editMessage(chatId, messageId, html, markup);
            } else {
                client.sendMessage(chatId, html, markup, null);
            }
        } catch (TelegramClient.TelegramException e) {
            if (guard.restricted()) log.warn("Вход через Telegram: доставка тестового сообщения не подтверждена");
            else log.warn("Вход через Telegram: сообщение в чат {} не отправлено: {}", chatId, e.getMessage());
        }
    }
}
