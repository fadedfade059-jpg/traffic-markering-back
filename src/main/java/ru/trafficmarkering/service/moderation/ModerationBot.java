package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.util.MoneyUtil;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/**
 * Бот модерации: менеджеру лентой приходят ролики, он принимает их полностью, со снижением или отклоняет.
 * Пускает только тех, кого супер-админ внёс в список; первым делом менеджер выбирает часы приёма.
 */
@Slf4j
@Component
public class ModerationBot {

    static final int REASON_MAX = 500;
    private static final String REDUCTION_PROMPT = "Снижение выплаты";
    private static final String REVISION_PROMPT = "Доработка статистики · заявка №";
    private static final Pattern REVISION = Pattern.compile(REVISION_PROMPT + "([0-9]{1,18})\\n.*", Pattern.DOTALL);
    private static final Pattern REDUCTION = Pattern.compile("([1-9][0-9]?)%?\\s+(.+)", Pattern.DOTALL);

    /** Часовые пояса для кнопок: смещение и подсказка-город */
    static final Map<String, String> ZONES = zones();

    private static Map<String, String> zones() {
        Map<String, String> zones = new LinkedHashMap<>();
        zones.put("+02:00", "UTC+2 · Калининград");
        zones.put("+03:00", "UTC+3 · Москва");
        zones.put("+04:00", "UTC+4 · Самара");
        zones.put("+05:00", "UTC+5 · Екатеринбург");
        zones.put("+06:00", "UTC+6 · Омск");
        zones.put("+07:00", "UTC+7 · Новосибирск");
        zones.put("+08:00", "UTC+8 · Иркутск");
        zones.put("+09:00", "UTC+9 · Якутск");
        zones.put("+10:00", "UTC+10 · Владивосток");
        zones.put("+12:00", "UTC+12 · Камчатка");
        zones.put("+00:00", "UTC+0 · Лондон");
        zones.put("+01:00", "UTC+1 · Берлин");
        return Collections.unmodifiableMap(zones);
    }

    private final ModerationTelegram telegram;
    private final ModerationQueue queue;
    private final ModeratorRoster roster;
    private final ModerationProperties properties;
    private final ModerationDigest digest;
    private final PayoutBot payouts;
    private final ModerationSessions sessions;
    private final Map<Long, Boolean> seenUpdates = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
            return size() > 2000;
        }
    });
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(500), r -> {
        Thread thread = new Thread(r, "moderation-bot");
        thread.setDaemon(true);
        return thread;
    });

    public ModerationBot(ModerationTelegram telegram, ModerationQueue queue, ModeratorRoster roster,
                         ModerationProperties properties, ModerationDigest digest, PayoutBot payouts,
                         ModerationSessions sessions) {
        this.sessions = sessions;
        this.payouts = payouts;
        this.digest = digest;
        this.properties = properties;
        this.telegram = telegram;
        this.queue = queue;
        this.roster = roster;
    }

    @PreDestroy
    public void stop() {
        executor.shutdown();
    }

    private TelegramClient client() {
        return telegram.client();
    }

    public void accept(JsonNode update) {
        long updateId = update.path("update_id").asLong(-1);
        if (updateId >= 0 && seenUpdates.put(updateId, Boolean.TRUE) != null) {
            return;
        }
        try {
            executor.execute(() -> handle(update));
        } catch (RejectedExecutionException e) {
            log.warn("Модерация: очередь бота переполнена, обновление {} пропущено", updateId);
        }
    }

    void handle(JsonNode update) {
        try {
            if (update.has("message")) {
                onMessage(update.get("message"));
            } else if (update.has("callback_query")) {
                onCallback(update.get("callback_query"));
            }
        } catch (RuntimeException e) {
            log.error("Модерация: ошибка обработки обновления Telegram", e);
        }
    }

    // ───────────────────────── сообщения ─────────────────────────

    private void onMessage(JsonNode message) {
        JsonNode chat = message.path("chat");
        if (!"private".equals(chat.path("type").asText())) {
            return;
        }
        long chatId = chat.path("id").asLong();
        JsonNode from = message.path("from");
        if (chatId <= 0 || chatId != from.path("id").asLong()) {
            return;
        }
        String text = message.path("text").asText("").strip();
        String command = "";
        if (text.startsWith("/")) {
            int space = text.indexOf(' ');
            command = (space < 0 ? text : text.substring(0, space)).toLowerCase(Locale.ROOT);
            command = command.contains("@") ? command.substring(0, command.indexOf('@')) : command;
            if (digest.handle(chatId, from.path("username").asText(null), command,
                    space < 0 ? "" : text.substring(space + 1).strip())) {
                return;
            }
        }

        String argument = text.contains(" ") ? text.substring(text.indexOf(' ') + 1).strip() : "";
        if (payouts.message(chatId, command, argument, message)) {
            return;
        }
        Optional<Moderator> found = access(from, chatId);
        if (found.isEmpty()) {
            if ("/start".equals(command) && payouts.start(chatId)) {
                return;
            }
            deny(chatId, from);
            return;
        }
        Moderator moderator = found.get();
        if (command.isEmpty() && !text.isEmpty()) {
            JsonNode prompt = message.path("reply_to_message");
            Matcher revision = REVISION.matcher(prompt.path("text").asText(""));
            if (revision.matches()) {
                if (text.length() > 300) {
                    reply(chatId, "Укажите до 300 символов и ответьте на тот же запрос.", null);
                    return;
                }
                var result = queue.requestRevision(Long.parseLong(revision.group(1)), chatId,
                        prompt.path("message_id").asLong(), text);
                reply(chatId, escape(result.toast()), null);
                return;
            }
            if (prompt.path("text").asText("").startsWith(REDUCTION_PROMPT)) {
                reductionReply(chatId, from.path("id").asLong(), prompt.path("message_id").asLong(),
                        message.path("message_id").asLong(), text);
                return;
            }
            Optional<Long> awaiting = queue.awaitingReason(from.path("id").asLong());
            if (awaiting.isPresent()) {
                long promptId = prompt.path("message_id").asLong();
                if (promptId <= 0 || !prompt.path("text").asText("").endsWith("Заявка №" + awaiting.get())) {
                    reply(chatId, "Ответьте на запрос причины по текущей заявке.", null);
                    return;
                }
                if (text.length() > REASON_MAX) {
                    reply(chatId, "Ответьте на запрос ещё раз. Причина отказа должна быть до 500 символов.", null);
                    return;
                }
                ModerationQueue.Outcome outcome = queue.rejectReply(awaiting.get(), chatId, promptId, text);
                reply(chatId, outcome.done() ? "❌ Отклонено." : escape(outcome.toast()), null);
                return;
            }
        }

        switch (command) {
            case "/start" -> {
                if (!moderator.scheduled()) {
                    reply(chatId, "Привет, " + escape(name(moderator)) + "! Вы в списке менеджеров модерации.\n\n"
                            + "Сюда будут приходить ролики: можно принять ролик, снизить выплату или отклонить заявку. "
                            + "На каждую заявку — " + holdLabel() + ", потом она уйдёт другому менеджеру.\n\n"
                            + "Сначала настроим, когда вам присылать заявки. Ваш часовой пояс:", zonesKeyboard());
                } else {
                    reply(chatId, statusText(moderator), statusKeyboard(moderator));
                }
            }
            case "/hours" -> reply(chatId, "Ваш часовой пояс:", zonesKeyboard());
            case "/off", "/pause" -> pause(chatId, moderator, null);
            case "/on", "/resume" -> resume(chatId, moderator, null);
            case "/stats" -> reply(chatId, statsText(moderator), null);
            case "/session" -> session(chatId, moderator, null, sessions.status(moderator.getId()));
            case "/revision" -> queue.currentRevisionCard(moderator.getId(), chatId).ifPresentOrElse(card -> {
                cardButtons(card.assignmentId(), chatId, card.messageId(), ModerationCard.revisionKeyboard(card.assignmentId()));
                reply(chatId, "Выберите причину под текущим роликом. «Назад» вернёт обычные кнопки.", null);
            }, () -> reply(chatId, "Нет активной карточки для доработки статистики.", null));
            case "/help" -> reply(chatId, helpText(), null);
            default -> reply(chatId, statusText(moderator), statusKeyboard(moderator));
        }
    }

    private void reductionReply(long chatId, long telegramId, long promptId, long replyId, String text) {
        Matcher match = REDUCTION.matcher(text);
        if (!match.matches() || match.group(2).isBlank() || match.group(2).strip().length() > REASON_MAX) {
            reply(chatId, "Ответьте на запрос «Снижение выплаты» ещё раз. Нужны целое число от 1 до 99 "
                    + "и причина до 500 символов. Пример: <code>20% Вставка без звука</code>", null);
            return;
        }
        var preview = queue.previewReduction(telegramId, promptId, replyId,
                Integer.parseInt(match.group(1)), match.group(2).strip());
        if (preview.isEmpty()) {
            reply(chatId, "Запрос устарел. Откройте актуальную карточку заявки.", null);
            return;
        }
        var draft = preview.get();
        String amounts = MoneyUtil.formatRubles(draft.original()) + " → " + MoneyUtil.formatRubles(draft.reduced());
        String textPreview = "Ролик <code>" + escape(draft.publicId()) + "</code> · снижение на <b>"
                + draft.percent() + "%</b>\nРасчёт сейчас: <b>" + amounts + "</b>"
                + (draft.conditionalBonuses() ? " при зачёте надбавок" : "")
                + "\nПричина для креатора: " + escape(draft.reason())
                + "\n\nПроцент сохранится при пересчёте. Одобрить ролик?";
        reply(chatId, textPreview, ModerationCard.reductionKeyboard(draft));
    }

    private Optional<Moderator> access(JsonNode from, long chatId) {
        String first = from.path("first_name").asText("");
        String last = from.path("last_name").asText("");
        String display = (first + " " + last).strip();
        return roster.access(from.path("id").asLong(), from.path("username").asText(null), display, chatId);
    }

    private void deny(long chatId, JsonNode from) {
        String username = from.path("username").asText("");
        if (username.isBlank()) {
            reply(chatId, "Сорри, этот бот только для менеджеров модерации. У вас в Telegram не задан ник (username) — "
                    + "задайте его в настройках Telegram и попросите администратора добавить вас в список.", null);
        } else {
            reply(chatId, "Сорри, вас нет в списке менеджеров модерации. Попросите администратора добавить "
                    + "<b>@" + escape(username) + "</b> — и нажмите /start ещё раз.", null);
        }
    }

    // ───────────────────────── кнопки ─────────────────────────

    private void onCallback(JsonNode query) {
        String callbackId = query.path("id").asText();
        String data = query.path("data").asText("");
        JsonNode from = query.path("from");
        long telegramId = from.path("id").asLong();
        long chatId = query.path("message").path("chat").path("id").asLong();
        long messageId = query.path("message").path("message_id").asLong();

        // Проверяем до access: тот запоминает адрес для отправки следующих карточек.
        if (telegramId <= 0 || telegramId != chatId
                || !"private".equals(query.path("message").path("chat").path("type").asText())) {
            client().answerCallback(callbackId, "Только в личном чате с ботом");
            return;
        }
        if (data.startsWith("pay:")) {
            payouts.callback(callbackId, chatId, messageId, data);
            return;
        }
        if (data.startsWith(ModerationDigest.CALLBACK)) {
            digest.callback(callbackId, chatId, from.path("username").asText(null),
                    data.substring(ModerationDigest.CALLBACK.length()));
            return;
        }

        Optional<Moderator> found = access(from, chatId);
        if (found.isEmpty()) {
            client().answerCallback(callbackId, "Вас нет в списке менеджеров");
            return;
        }
        Moderator moderator = found.get();
        String[] parts = data.split(":", 3);
        String action = parts[0];
        try {
            switch (action) {
                case "sess" -> {
                    long mid = moderator.getId();
                    var state = switch (parts[1]) {
                        case "start" -> sessions.start(mid, Long.parseLong(parts[2]));
                        case "finish" -> sessions.finish(mid, Long.parseLong(parts[2]));
                        default -> sessions.status(mid);
                    };
                    if ("start".equals(parts[1]) || "finish".equals(parts[1])) {
                        queue.kick();
                    }
                    client().answerCallback(callbackId, null);
                    session(chatId, moderator, messageId, state);
                }
                case "rev" -> {
                    long id = Long.parseLong(parts[1]);
                    if (!queue.openRevision(id, telegramId, messageId)) {
                        client().answerCallback(callbackId, "Доработка недоступна для этой карточки");
                        return;
                    }
                    client().answerCallback(callbackId, "Какую часть статистики нужно исправить?");
                    cardButtons(id, chatId, messageId, ModerationCard.revisionKeyboard(id));
                }
                case "rvp", "rvt" -> {
                    long id = Long.parseLong(parts[1]);
                    boolean custom = "rvt".equals(action);
                    String reason = custom ? null : ModerationCard.REVISION_REASONS.get(Integer.parseInt(parts[2]));
                    if (!queue.ownsActive(id, telegramId) || queue.trial(id, telegramId)) {
                        client().answerCallback(callbackId, "Запрос недоступен");
                        return;
                    }
                    client().answerCallback(callbackId, null);
                    String note = custom ? REVISION_PROMPT + id
                            + "\nОтветьте на это сообщение. Креатор получит ваш текст сразу, до 300 символов."
                            : "🔄 <b>Запросить новую запись статистики?</b>\n\n" + escape(reason)
                            + "\n\nЗаявка сохранится. Креатор сможет прислать исправление в личном кабинете.";
                    var sent = client().sendMessage(chatId, note, custom
                            ? Map.of("force_reply", true, "input_field_placeholder", "Что исправить в записи")
                            : ModerationCard.revisionConfirm(id), messageId);
                    long promptId = sent.path("message_id").asLong();
                    if (!queue.beginRevision(id, telegramId, messageId, promptId, reason) && promptId > 0) {
                        client().deleteMessage(chatId, promptId);
                    }
                }
                case "rvs", "rve" -> {
                    long id = Long.parseLong(parts[1]);
                    ModerationQueue.Outcome result;
                    if ("rvs".equals(action)) {
                        result = queue.requestRevision(id, telegramId, messageId, null);
                    } else {
                        result = queue.cancelRevision(id, telegramId, messageId)
                                ? new ModerationQueue.Outcome(true, "Выберите другую причину в карточке")
                                : ModerationQueue.Outcome.fail("Запрос устарел");
                    }
                    client().answerCallback(callbackId, result.toast());
                    if (!result.done() || !client().tryEditMessage(chatId, messageId, escape(result.toast()))) {
                        client().editMarkup(chatId, messageId, null);
                    }
                }
                case "ok" -> {
                    ModerationQueue.Outcome outcome = queue.decide(Long.parseLong(parts[1]), telegramId,
                            ApplicationStatus.APPROVED, null);
                    client().answerCallback(callbackId, outcome.toast());
                }
                case "skip" -> {
                    var outcome = queue.skip(Long.parseLong(parts[1]), telegramId, messageId, null);
                    client().answerCallback(callbackId, outcome.toast());
                }
                case "cut" -> {
                    long id = Long.parseLong(parts[1]);
                    if (!queue.ownsActive(id, telegramId)) {
                        client().answerCallback(callbackId, "Заявка уже закрыта");
                        return;
                    }
                    client().answerCallback(callbackId, null);
                    JsonNode prompt = client().sendMessage(chatId, REDUCTION_PROMPT
                                    + "\nОтветьте на это сообщение. Укажите процент снижения (1–99) и причину "
                                    + "для креатора. Например, <code>20% Вставка без звука</code>."
                                    + "\nПеред одобрением вы увидите расчёт.",
                            Map.of("force_reply", true, "input_field_placeholder", "20% Причина снижения"), messageId);
                    if (!queue.beginReduction(id, telegramId, prompt.path("message_id").asLong())) {
                        client().deleteMessage(chatId, prompt.path("message_id").asLong());
                    }
                }
                case "apply", "cancel", "skipcut" -> {
                    long id = Long.parseLong(parts[1]);
                    long replyId = Long.parseLong(parts[2]);
                    ModerationQueue.Outcome result;
                    if ("skipcut".equals(action)) {
                        result = queue.skip(id, telegramId, messageId, replyId);
                    } else if ("apply".equals(action)) {
                        result = queue.confirmReduction(id, telegramId, replyId);
                    } else {
                        result = queue.cancelReduction(id, telegramId, replyId)
                                ? new ModerationQueue.Outcome(true, "Снижение отменено. Выберите действие в карточке.")
                                : ModerationQueue.Outcome.fail("Подтверждение устарело");
                    }
                    client().answerCallback(callbackId, result.toast());
                    // При двойном нажатии запоздалый ответ не должен затереть уже показанное решение.
                    if (!result.done() || !client().tryEditMessage(chatId, messageId, escape(result.toast()))) {
                        client().editMarkup(chatId, messageId, null);
                    }
                }
                case "no" -> {
                    long id = Long.parseLong(parts[1]);
                    if (queue.resetInput(id, telegramId)) {
                        cardButtons(id, chatId, messageId, ModerationCard.reasonsKeyboard(id));
                        client().answerCallback(callbackId, "Выберите причину — её увидит креатор");
                    } else {
                        client().answerCallback(callbackId, "Заявка уже закрыта");
                    }
                }
                case "rj" -> {
                    int index = Integer.parseInt(parts[2]);
                    String reason = index >= 0 && index < ModerationCard.REASONS.size() ? ModerationCard.REASONS.get(index) : null;
                    if (reason == null) {
                        client().answerCallback(callbackId, "Причина не найдена");
                        return;
                    }
                    ModerationQueue.Outcome outcome = queue.decide(Long.parseLong(parts[1]), telegramId,
                            ApplicationStatus.REJECTED, reason);
                    client().answerCallback(callbackId, outcome.toast());
                }
                case "rt" -> {
                    long id = Long.parseLong(parts[1]);
                    if (!queue.ownsActive(id, telegramId)) {
                        client().answerCallback(callbackId, "Заявка уже закрыта");
                        return;
                    }
                    client().answerCallback(callbackId, null);
                    JsonNode prompt = client().sendMessage(chatId, "✍️ Напишите причину отказа одним сообщением.\nЗаявка №" + id,
                            Map.of("force_reply", true, "input_field_placeholder", "Причина отказа"), messageId);
                    if (!queue.beginRejection(id, telegramId, prompt.path("message_id").asLong())) {
                        client().deleteMessage(chatId, prompt.path("message_id").asLong());
                    }
                }
                case "bk" -> {
                    long id = Long.parseLong(parts[1]);
                    if (queue.resetInput(id, telegramId)) {
                        cardButtons(id, chatId, messageId, ModerationCard.decisionKeyboard(id, queue.trial(id, telegramId)));
                    }
                    client().answerCallback(callbackId, null);
                }
                case "tz" -> {
                    String offset = data.substring(3);
                    if (!ZONES.containsKey(offset)) {
                        client().answerCallback(callbackId, "Неизвестный пояс");
                        return;
                    }
                    roster.update(moderator.getId(), m -> m.setUtcOffset(offset));
                    client().answerCallback(callbackId, null);
                    client().editMessage(chatId, messageId, "Пояс: <b>" + ZONES.get(offset) + "</b>.\n\n"
                            + "С какого часа присылать заявки?", fromHoursKeyboard());
                }
                case "hf" -> {
                    int fromHour = hour(parts[1]);
                    client().answerCallback(callbackId, null);
                    client().editMessage(chatId, messageId, String.format("С <b>%02d:00</b>. До какого часа?", fromHour),
                            toHoursKeyboard(fromHour));
                }
                case "ht" -> saveHours(callbackId, chatId, messageId, moderator, hour(parts[1]), hour(parts[2]));
                case "h24" -> saveHours(callbackId, chatId, messageId, moderator, 0, 0);
                case "ps" -> {
                    client().answerCallback(callbackId, null);
                    pause(chatId, moderator, messageId);
                }
                case "go" -> {
                    client().answerCallback(callbackId, null);
                    resume(chatId, moderator, messageId);
                }
                case "hr" -> {
                    client().answerCallback(callbackId, null);
                    client().editMessage(chatId, messageId, "Ваш часовой пояс:", zonesKeyboard());
                }
                default -> client().answerCallback(callbackId, null);
            }
        } catch (NumberFormatException | IndexOutOfBoundsException e) {
            client().answerCallback(callbackId, "Кнопка устарела");
        }
    }

    private static int hour(String value) {
        int hour = Integer.parseInt(value);
        if (hour < 0 || hour > 23) {
            throw new NumberFormatException("hour");
        }
        return hour;
    }

    private void session(long chatId, Moderator moderator, Long messageId, ModerationSessions.Progress state) {
        var rows = new ArrayList<List<Map<String, Object>>>();
        String text = "<b>Сессия модерации</b>\n";
        if (!state.active()) {
            text += "Сейчас работает обычная очередь. В начале прохода зафиксируем доступные заявки, включая текущую. "
                    + "Новые заявки и исправления останутся на следующий проход. Коллеги могут работать параллельно.";
        } else {
            text += "<b>" + state.label() + "</b>\n" + (state.exhausted()
                    ? "Проход завершён. Начните новый, чтобы проверить новые и отложенные ролики."
                    : "Считаем текущую заявку и работы, которые ещё проверяют коллеги. "
                    + "«Пропустить» отложит ролик до следующего прохода без отказа.");
        }
        if (!moderator.scheduled()) {
            text += "\nСначала настройте часы приёма через /hours.";
        } else if (!moderator.active()) {
            text += "\nПриём на паузе. Продолжить — /on.";
        } else if (!moderator.worksAt(Instant.now())) {
            text += "\nКарточки поступят в ваши рабочие часы.";
        }
        if (!state.active() || state.exhausted()) {
            rows.add(List.of(button(state.active() ? "Новый проход" : "Начать проход", "sess:start:" + state.sessionId())));
        }
        if (state.active()) {
            rows.add(List.of(button("Обновить счётчик", "sess:show")));
            rows.add(List.of(button("Вернуться к обычной очереди", "sess:finish:" + state.sessionId())));
        }
        show(chatId, messageId, text, keyboard(rows));
    }

    private void saveHours(String callbackId, long chatId, long messageId, Moderator moderator, int from, int to) {
        Moderator updated = roster.update(moderator.getId(), m -> {
            m.setWorkFrom(from);
            m.setWorkTo(to);
            if (m.getUtcOffset() == null) {
                m.setUtcOffset("+03:00");
            }
        });
        client().answerCallback(callbackId, "Сохранено");
        String now = !updated.active()
                ? "Сейчас вы неактивны — чтобы получать заявки, нажмите /on."
                : updated.worksAt(Instant.now())
                ? "Сейчас рабочее время — первая заявка придёт, как только появится ролик на модерации."
                : "Сейчас не ваше время — заявки начнут приходить в начале окна.";
        client().editMessage(chatId, messageId, "✅ Заявки будут приходить: <b>" + escape(updated.scheduleLabel()) + "</b>.\n"
                + now + "\n\nПоменять часы — /hours, стать неактивным — /off.", statusKeyboard(updated));
    }

    private void pause(long chatId, Moderator moderator, Long messageId) {
        Moderator updated = roster.update(moderator.getId(), m -> m.setPaused(true));
        String text = "⚪ Вы <b>неактивны</b>: новые заявки не приходят. Текущую, если она есть, ещё можно решить.\n"
                + "Снова принимать заявки — /on";
        show(chatId, messageId, text, statusKeyboard(updated));
    }

    private void resume(long chatId, Moderator moderator, Long messageId) {
        Moderator updated = roster.update(moderator.getId(), m -> {
            m.setPaused(false);
            m.setMissedInRow(0);
        });
        if (!updated.scheduled()) {
            show(chatId, messageId, "Сначала выберите часовой пояс:", zonesKeyboard());
            return;
        }
        var progress = sessions.status(updated.getId());
        String text = progress.active() ? "🟢 Приём включён по расписанию. " + progress.label() + ". Управление — /session."
                : updated.worksAt(Instant.now())
                ? "🟢 Вы <b>активны</b> — заявки уже идут. Роликов в очереди: " + roster.waiting() + "."
                : "🟢 Вы <b>активны</b> — заявки придут в ваши часы: " + escape(updated.scheduleLabel()) + ".";
        show(chatId, messageId, text, statusKeyboard(updated));
    }

    private void show(long chatId, Long messageId, String text, Map<String, Object> markup) {
        if (messageId != null) {
            client().editMessage(chatId, messageId, text, markup);
        } else {
            reply(chatId, text, markup);
        }
    }

    // ───────────────────────── тексты и разметка ─────────────────────────

    private String statusText(Moderator moderator) {
        StringBuilder text = new StringBuilder("👤 <b>").append(escape(name(moderator))).append("</b>, менеджер модерации\n");
        text.append("Часы: ").append(escape(moderator.scheduleLabel())).append('\n');
        if (!moderator.active()) {
            text.append("Статус: ⚪ неактивен — заявки не приходят, включиться — /on\n");
        } else if (moderator.worksAt(Instant.now())) {
            text.append("Статус: 🟢 активен, принимаете заявки\n");
        } else {
            text.append("Статус: 🟢 активен, но сейчас не ваши часы\n");
        }
        text.append("Роликов в очереди: ").append(roster.waiting());
        var progress = sessions.status(moderator.getId());
        if (progress.active()) {
            text.append("\nСессия · ").append(progress.label()).append(" · /session");
        }
        return text.toString();
    }

    private String statsText(Moderator moderator) {
        long[] stats = roster.stats(moderator.getId());
        return "📊 <b>Ваша статистика</b>\n"
                + "За сутки решено: " + stats[3] + "\n"
                + "Всего принято: " + stats[0] + "\n"
                + "Всего отклонено: " + stats[1] + "\n"
                + "Пропущено (время вышло): " + stats[2];
    }

    private String helpText() {
        return "Как это работает:\n"
                + "• Ролики на модерации раздаются менеджерам по одному. Пока вы не ответили, следующий не придёт.\n"
                + "• На заявку — " + holdLabel() + ". Не успели — она уйдёт другому менеджеру.\n"
                + "• «Пропустить» вернёт ролик в очередь без отказа и штрафа. Другие менеджеры смогут взять его сразу. "
                + "В обычном режиме ролик может вернуться через " + holdLabel() + ". Тестовая заявка завершится.\n"
                + "• /session — пройти фиксированный список. Пропущенные ролики вернутся только в новом проходе.\n"
                + "• «На доработку» или /revision — попросить исправить запись статистики в той же заявке.\n"
                + (properties.getPauseAfterMissed() > 0 ? "• Автопауза после " + properties.getPauseAfterMissed()
                + " просрочек подряд. Включиться снова — /on.\n" : "")
                + "• «Снизить выплату» — ответьте процентом и причиной, проверьте расчёт и подтвердите.\n"
                + "• «Отклонить» просит причину: выберите готовую или напишите свою — её увидит креатор.\n\n"
                + "/on — активен, /off — неактивен (перерыв), /hours — часы приёма, /stats — статистика.\n"
                + "/digest — сводка для администратора и выбор периода.";
    }

    private String holdLabel() {
        return minutes(properties.getHoldMinutes());
    }

    private void cardButtons(long id, long chat, long message, Object buttons) {
        queue.noteKeyboard(id, chat, buttons);
        client().editMarkup(chat, message, buttons);
    }

    static String minutes(int minutes) {
        int mod10 = minutes % 10;
        int mod100 = minutes % 100;
        String word = mod10 == 1 && mod100 != 11 ? "минута"
                : mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14) ? "минуты" : "минут";
        return minutes + " " + word;
    }

    private static String name(Moderator moderator) {
        return moderator.getDisplayName() != null && !moderator.getDisplayName().isBlank()
                ? moderator.getDisplayName() : "@" + moderator.getUsername();
    }

    private static Map<String, Object> statusKeyboard(Moderator moderator) {
        List<Map<String, Object>> row = new ArrayList<>();
        row.add(moderator.active() ? button("⚪ Стать неактивным", "ps") : button("🟢 Стать активным", "go"));
        row.add(button("🕘 Часы", "hr"));
        return keyboard(List.of(row, List.of(button("📋 Сессия модерации", "sess:show"))));
    }

    static Map<String, Object> zonesKeyboard() {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        List<Map<String, Object>> row = new ArrayList<>();
        for (Map.Entry<String, String> zone : ZONES.entrySet()) {
            row.add(button(zone.getValue(), "tz:" + zone.getKey()));
            if (row.size() == 2) {
                rows.add(row);
                row = new ArrayList<>();
            }
        }
        if (!row.isEmpty()) {
            rows.add(row);
        }
        return keyboard(rows);
    }

    static Map<String, Object> fromHoursKeyboard() {
        List<List<Map<String, Object>>> rows = hours(hour -> "hf:" + hour);
        rows.add(List.of(button("Круглосуточно", "h24")));
        return keyboard(rows);
    }

    static Map<String, Object> toHoursKeyboard(int from) {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        List<Map<String, Object>> row = new ArrayList<>();
        // «до» — следующие 23 часа после «с», по кругу: окно может идти через полночь
        for (int step = 1; step < 24; step++) {
            int hour = (from + step) % 24;
            row.add(button(String.format("%02d:00", hour), "ht:" + from + ":" + hour));
            if (row.size() == 6) {
                rows.add(row);
                row = new ArrayList<>();
            }
        }
        if (!row.isEmpty()) {
            rows.add(row);
        }
        return keyboard(rows);
    }

    private static List<List<Map<String, Object>>> hours(java.util.function.IntFunction<String> data) {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        List<Map<String, Object>> row = new ArrayList<>();
        for (int hour = 0; hour < 24; hour++) {
            row.add(button(String.format("%02d:00", hour), data.apply(hour)));
            if (row.size() == 6) {
                rows.add(row);
                row = new ArrayList<>();
            }
        }
        return rows;
    }

    private void reply(long chatId, String html, Object markup) {
        try {
            client().sendMessage(chatId, html, markup, null);
        } catch (RuntimeException e) {
            log.warn("Модерация: не удалось ответить в чат {}: {}", chatId, e.getMessage());
        }
    }
}
