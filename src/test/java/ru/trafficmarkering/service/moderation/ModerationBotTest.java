package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Бот модерации: команды менеджера и кнопки под карточкой ролика */
class ModerationBotTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long TG = 100L;
    private static final long CHAT = TG;
    private static final long MSG = 42L;

    private final ModerationTelegram telegram = mock(ModerationTelegram.class);
    private final TelegramClient client = mock(TelegramClient.class);
    private final ModerationQueue queue = mock(ModerationQueue.class);
    private final ModeratorRoster roster = mock(ModeratorRoster.class);
    private final ModerationSessions sessions = mock(ModerationSessions.class);
    private final ModerationProperties properties = new ModerationProperties();
    private ModerationBot bot;
    private Moderator moderator;

    @BeforeEach
    void setUp() {
        when(telegram.client()).thenReturn(client);
        when(sessions.status(7L)).thenReturn(new ModerationSessions.Progress(false, 0, 0, 0));
        bot = new ModerationBot(telegram, queue, roster, properties, mock(ModerationDigest.class), mock(PayoutBot.class), sessions);
        moderator = Moderator.builder().id(7L).username("ivan_moder").telegramId(TG).chatId(CHAT)
                .utcOffset("+00:00").workFrom(0).workTo(0).build();
        when(roster.access(eq(TG), any(), any(), anyLong())).thenAnswer(inv -> Optional.of(moderator));
        when(roster.update(eq(7L), any())).thenAnswer(inv -> {
            Consumer<Moderator> change = inv.getArgument(1);
            change.accept(moderator);
            return moderator;
        });
        when(roster.waiting()).thenReturn(4L);
    }

    @AfterEach
    void tearDown() {
        bot.stop();
    }

    // ───────── обновления Telegram ─────────

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode text(String text) {
        return text(text, "ivan_moder");
    }

    private static JsonNode text(String text, String username) {
        Map<String, Object> from = new java.util.HashMap<>(Map.of("id", TG, "first_name", "Иван", "last_name", "Петров"));
        if (username != null) {
            from.put("username", username);
        }
        return JSON.valueToTree(Map.of("update_id", 1, "message", Map.of(
                "chat", Map.of("id", CHAT, "type", "private"),
                "from", from,
                "text", text)));
    }

    private static JsonNode button(String data) {
        return JSON.valueToTree(Map.of("update_id", 2, "callback_query", Map.of(
                "id", "cb-1",
                "data", data,
                "from", Map.of("id", TG, "username", "ivan_moder", "first_name", "Иван"),
                "message", Map.of("message_id", MSG, "chat", Map.of("id", CHAT, "type", "private")))));
    }

    @Test
    void forwardedButtonsNeverChangeTheDeliveryChatOrDecideAnApplication() {
        bot.handle(JSON.valueToTree(Map.of("callback_query", Map.of(
                "id", "cb-forward", "data", "ok:5", "from", Map.of("id", TG),
                "message", Map.of("message_id", MSG, "chat", Map.of("id", -200, "type", "group"))))));
        verify(client).answerCallback("cb-forward", "Только в личном чате с ботом");
        verifyNoInteractions(roster, queue);
    }

    private String lastReply() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(client).sendMessage(eq(CHAT), text.capture(), any(), isNull());
        return text.getValue();
    }

    private String lastEdit() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(client).editMessage(eq(CHAT), eq(MSG), text.capture(), any());
        return text.getValue();
    }

    /** Окно приёма, которое точно не включает текущий час (даже если час сменится во время теста) */
    private void outsideWorkingHours() {
        int hour = Instant.now().atOffset(ZoneOffset.UTC).getHour();
        moderator.setWorkFrom((hour + 3) % 24);
        moderator.setWorkTo((hour + 5) % 24);
    }

    // ───────── доступ ─────────

    @Test
    @DisplayName("Сообщения из групп бот игнорирует")
    void groupChatsIgnored() {
        bot.handle(json("""
                {"update_id": 3, "message": {"chat": {"id": -1, "type": "group"}, "from": {"id": 100}, "text": "/start"}}
                """));
        verifyNoInteractions(roster, client);
    }

    @Test
    @DisplayName("Не из списка — бот просит администратора добавить ник")
    void strangerIsDenied() {
        when(roster.access(eq(TG), eq("stranger_user"), any(), anyLong())).thenReturn(Optional.empty());
        bot.handle(text("/start", "stranger_user"));
        verify(roster).access(TG, "stranger_user", "Иван Петров", CHAT);
        assertThat(lastReply()).contains("вас нет в списке", "@stranger_user");
    }

    @Test
    @DisplayName("Без ника в Telegram — бот просит его задать")
    void strangerWithoutUsername() {
        when(roster.access(eq(TG), isNull(), any(), anyLong())).thenReturn(Optional.empty());
        bot.handle(text("/start", null));
        assertThat(lastReply()).contains("не задан ник");
    }

    @Test
    @DisplayName("Кнопку нажал не менеджер — всплывашка «Вас нет в списке»")
    void strangerButton() {
        when(roster.access(eq(TG), any(), any(), anyLong())).thenReturn(Optional.empty());
        bot.handle(button("ok:5"));
        verify(client).answerCallback("cb-1", "Вас нет в списке менеджеров");
        verifyNoInteractions(queue);
    }

    // ───────── команды ─────────

    @Test
    @DisplayName("/start впервые — приветствие и выбор часового пояса")
    void firstStartAsksTimezone() {
        moderator.setUtcOffset(null);
        moderator.setDisplayName("Иван Петров");
        bot.handle(text("/start"));
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<String> reply = ArgumentCaptor.forClass(String.class);
        verify(client).sendMessage(eq(CHAT), reply.capture(), markup.capture(), isNull());
        assertThat(reply.getValue()).contains("Привет, Иван Петров", "30 минут");
        assertThat(markup.getValue()).isEqualTo(ModerationBot.zonesKeyboard());
    }

    @Test
    @DisplayName("/start@bot настроенного менеджера — статус и очередь")
    void startShowsStatus() {
        bot.handle(text("/start@offer_moderation_bot"));
        assertThat(lastReply()).contains("@ivan_moder", "круглосуточно (UTC)", "принимаете заявки", "Роликов в очереди: 4");
    }

    @Test
    @DisplayName("Статус неактивного и вне часов")
    void statusWhenPausedOrOffHours() {
        moderator.setPaused(true);
        bot.handle(text("что-нибудь"));
        assertThat(lastReply()).contains("неактивен");

        moderator.setPaused(false);
        outsideWorkingHours();
        org.mockito.Mockito.clearInvocations(client);
        bot.handle(text("/unknown"));
        assertThat(lastReply()).contains("сейчас не ваши часы");
    }

    @Test
    @DisplayName("/hours — снова выбор часового пояса")
    void hoursCommand() {
        bot.handle(text("/hours"));
        verify(client).sendMessage(CHAT, "Ваш часовой пояс:", ModerationBot.zonesKeyboard(), null);
    }

    @Test
    @DisplayName("/off — менеджер неактивен, кнопка «Стать активным»")
    void offPausesModerator() {
        bot.handle(text("/off"));
        assertThat(moderator.isPaused()).isTrue();
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(CHAT), contains("неактивны"), markup.capture(), isNull());
        assertThat(markup.getValue().toString()).contains("callback_data=go");
    }

    @Test
    @DisplayName("/on — активен, пропуски обнулены, заявки уже идут")
    void onResumesModerator() {
        moderator.setPaused(true);
        moderator.setMissedInRow(3);
        bot.handle(text("/resume"));
        assertThat(moderator.isPaused()).isFalse();
        assertThat(moderator.getMissedInRow()).isZero();
        assertThat(lastReply()).contains("заявки уже идут", "Роликов в очереди: 4");
    }

    @Test
    @DisplayName("/on вне часов — заявки придут в начале окна")
    void onOutsideHours() {
        outsideWorkingHours();
        bot.handle(text("/on"));
        assertThat(lastReply()).contains("заявки придут в ваши часы");
    }

    @Test
    @DisplayName("/on без настроенных часов — сначала часовой пояс")
    void onWithoutSchedule() {
        moderator.setUtcOffset(null);
        bot.handle(text("/on"));
        verify(client).sendMessage(CHAT, "Сначала выберите часовой пояс:", ModerationBot.zonesKeyboard(), null);
    }

    @Test
    @DisplayName("/stats — статистика менеджера")
    void statsCommand() {
        when(roster.stats(7L)).thenReturn(new long[]{5, 2, 1, 3});
        bot.handle(text("/stats"));
        assertThat(lastReply()).contains("За сутки решено: 3", "Всего принято: 5", "Всего отклонено: 2", "время вышло): 1");
    }

    @Test
    @DisplayName("/help — правила с текущими настройками")
    void helpCommand() {
        properties.setHoldMinutes(21);
        bot.handle(text("/help"));
        assertThat(lastReply()).contains("21 минута", "«Пропустить»", "Автопауза после 3 просрочек");
    }

    @Test
    @DisplayName("Ответ не ушёл (Telegram недоступен) — бот не падает")
    void replyFailureSwallowed() {
        when(client.sendMessage(anyLong(), anyString(), any(), any())).thenThrow(new RuntimeException("timeout"));
        bot.handle(text("/help"));
        verify(client).sendMessage(eq(CHAT), anyString(), isNull(), isNull());
    }

    // ───────── своя причина отказа ─────────

    private static JsonNode rejectionReply(String text) {
        return JSON.valueToTree(Map.of("message", Map.of(
                "chat", Map.of("id", CHAT, "type", "private"), "from", Map.of("id", TG),
                "reply_to_message", Map.of("message_id", 51, "text", "Напишите причину отказа.\nЗаявка №11"),
                "text", text)));
    }

    @Test
    void revisionCommandCanOpenTheMenuOnAnAlreadyDeliveredCard() {
        when(queue.currentRevisionCard(7L, TG)).thenReturn(Optional.of(new ModerationQueue.RevisionCard(11L, 47L)));
        bot.handle(text("/revision"));
        verify(client).editMarkup(TG, 47L, ModerationCard.revisionKeyboard(11L));
        assertThat(lastReply()).contains("Выберите причину");
        verify(queue, never()).requestRevision(anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void sessionMenuStartsOnePassShowsProgressAndDoesNotResumeAPausedManager() {
        moderator.setPaused(true);
        bot.handle(text("/session"));
        assertThat(lastReply()).contains("обычная очередь", "паузе", "/on");
        verify(client).sendMessage(eq(TG), anyString(), eq(Map.of("inline_keyboard", List.of(List.of(
                TelegramClient.button("Начать проход", "sess:start:0"))))), isNull());
        when(sessions.start(7L, 0L)).thenReturn(new ModerationSessions.Progress(true, 5, 5, 61));
        bot.handle(button("sess:start:0"));
        assertThat(lastEdit()).contains("Осталось 5 из 5", "паузе", "коллеги");
        verify(queue).kick();
        verify(roster, never()).update(anyLong(), any());
        assertThat(moderator.isPaused()).isTrue();
    }

    @Test
    void finishedPassOffersRestartAndCanBeLeftWithoutDecidingAnything() {
        when(sessions.status(7L)).thenReturn(new ModerationSessions.Progress(true, 0, 12, 72));
        bot.handle(text("/session"));
        assertThat(lastReply()).contains("Осталось 0 из 12", "Проход завершён");
        when(sessions.finish(7L, 72L)).thenReturn(new ModerationSessions.Progress(false, 0, 0, 0));
        bot.handle(button("sess:finish:72"));
        assertThat(lastEdit()).contains("обычная очередь");
        verify(queue).kick();
        org.mockito.Mockito.verifyNoMoreInteractions(queue);
    }

    @Test
    void revisionMenuPreviewsTheActualTextAndUsesTheCurrentPromptForConfirmation() {
        assertThat(ModerationCard.decisionKeyboard(11).toString()).contains("На доработку", "rev:11");
        assertThat(ModerationCard.decisionKeyboard(11, true).toString()).doesNotContain("rev:");
        when(queue.openRevision(11L, TG, MSG)).thenReturn(true);
        bot.handle(button("rev:11"));
        verify(client).editMarkup(CHAT, MSG, ModerationCard.revisionKeyboard(11));
        when(queue.ownsActive(11L, TG)).thenReturn(true);
        String reason = ModerationCard.REVISION_REASONS.get(2);
        when(client.sendMessage(eq(CHAT), contains(reason), eq(ModerationCard.revisionConfirm(11)), eq(MSG)))
                .thenReturn(json("{\"message_id\":51}"));
        when(queue.beginRevision(11, TG, MSG, 51, reason)).thenReturn(true);
        bot.handle(button("rvp:11:2"));
        verify(queue).beginRevision(11, TG, MSG, 51, reason);
        verify(queue, never()).requestRevision(anyLong(), anyLong(), anyLong(), any());
        when(queue.requestRevision(11, TG, 51, null)).thenReturn(new ModerationQueue.Outcome(true, "На доработке"));
        JsonNode confirm = button("rvs:11");
        ((com.fasterxml.jackson.databind.node.ObjectNode) confirm.at("/callback_query/message")).put("message_id", 51);
        bot.handle(confirm);
        verify(queue).requestRevision(11, TG, 51, null);
        verify(client).answerCallback("cb-1", "На доработке");
    }

    @Test
    void customRevisionUsesExactPromptAndRejectsOversizeText() {
        when(queue.ownsActive(11L, TG)).thenReturn(true);
        var prompt = ArgumentCaptor.forClass(String.class);
        when(client.sendMessage(eq(CHAT), prompt.capture(), any(), eq(MSG))).thenReturn(json("{\"message_id\":51}"));
        when(queue.beginRevision(11, TG, MSG, 51, null)).thenReturn(true);
        bot.handle(button("rvt:11"));
        String note = prompt.getValue();
        assertThat(note).contains("Доработка статистики", "300");
        var reply = rejectionReply("А".repeat(301));
        ((com.fasterxml.jackson.databind.node.ObjectNode) reply.at("/message/reply_to_message")).put("text", note);
        bot.handle(reply);
        verify(queue, never()).requestRevision(anyLong(), anyLong(), anyLong(), any());
        ((com.fasterxml.jackson.databind.node.ObjectNode) reply.at("/message")).put("text", "Покажите географию");
        when(queue.requestRevision(11, TG, 51, "Покажите географию"))
                .thenReturn(new ModerationQueue.Outcome(true, "Возвращено"));
        bot.handle(reply);
        verify(queue).requestRevision(11, TG, 51, "Покажите географию");
        verify(queue, never()).rejectReply(anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void plainTextWhileAwaitingReasonCannotRejectVideo() {
        when(queue.awaitingReason(TG)).thenReturn(Optional.of(11L));
        bot.handle(text("Привет!"));
        verify(queue, never()).rejectReply(anyLong(), anyLong(), anyLong(), anyString());
        verify(queue, never()).decide(anyLong(), anyLong(), any(), any());
        assertThat(lastReply()).contains("Ответьте на запрос причины");
    }

    @Test
    @DisplayName("Ответ на запрос «Своя причина» — отказ с этой причиной")
    void customReasonRejects() {
        when(queue.awaitingReason(TG)).thenReturn(Optional.of(11L));
        when(queue.rejectReply(11L, TG, 51L, "Звук не слышно"))
                .thenReturn(new ModerationQueue.Outcome(true, "Отклонено"));
        bot.handle(rejectionReply("Звук не слышно"));
        assertThat(lastReply()).startsWith("❌ Отклонено");
    }

    @Test
    @DisplayName("Длинную причину нельзя молча обрезать и отправить креатору")
    void longReasonNeedsAnotherReply() {
        when(queue.awaitingReason(TG)).thenReturn(Optional.of(11L));
        bot.handle(rejectionReply("x".repeat(499) + "🎬"));
        verify(queue, never()).rejectReply(anyLong(), anyLong(), anyLong(), anyString());
        assertThat(lastReply()).contains("до 500 символов");
    }

    @Test
    void rejectionFailureIsEscaped() {
        when(queue.awaitingReason(TG)).thenReturn(Optional.of(11L));
        when(queue.rejectReply(11L, TG, 51L, "Причина"))
                .thenReturn(new ModerationQueue.Outcome(false, "Отклик <уже> решён"));
        bot.handle(rejectionReply("Причина"));
        assertThat(lastReply()).isEqualTo("Отклик &lt;уже&gt; решён");
    }

    @Test
    @DisplayName("Обычный текст без ожидания причины — показываем статус")
    void plainTextShowsStatus() {
        when(queue.awaitingReason(TG)).thenReturn(Optional.empty());
        bot.handle(text("привет"));
        verify(queue, never()).decide(anyLong(), anyLong(), any(), any());
        assertThat(lastReply()).contains("менеджер модерации");
    }

    // ───────── кнопки под карточкой ─────────

    @Test
    void replyToCancelledTrialCannotRejectNextVideo() {
        when(queue.awaitingReason(TG)).thenReturn(Optional.of(11L));
        bot.handle(JSON.valueToTree(Map.of("message", Map.of(
                "chat", Map.of("id", CHAT, "type", "private"), "from", Map.of("id", TG),
                "reply_to_message", Map.of("message_id", 49, "text", "Напишите причину отказа.\nЗаявка №10"),
                "text", "Ответ на старый тест"))));
        verify(queue, never()).decide(anyLong(), anyLong(), any(), any());
        assertThat(lastReply()).contains("текущей заявке");
    }

    private static JsonNode reductionText(String text) {
        return JSON.valueToTree(Map.of("message", Map.of(
                "chat", Map.of("id", CHAT, "type", "private"), "from", Map.of("id", TG),
                "reply_to_message", Map.of("message_id", 51, "text", "Снижение выплаты\nОтветьте на это сообщение"),
                "message_id", 52, "text", text)));
    }

    @Test
    void reductionPromptIsBoundToTelegramMessage() {
        when(queue.ownsActive(5L, TG)).thenReturn(true);
        when(client.sendMessage(eq(CHAT), contains("Снижение выплаты"), any(), eq(MSG)))
                .thenReturn(json("{\"message_id\":51}"));
        when(queue.beginReduction(5L, TG, 51L)).thenReturn(true);
        bot.handle(button("cut:5"));
        verify(queue).beginReduction(5L, TG, 51L);
        bot.handle(button("cut:9"));
        verify(client).answerCallback("cb-1", "Заявка уже закрыта");
    }

    @Test
    void reductionPreviewEscapesReasonAndNeedsConfirmation() {
        var draft = new ModerationQueue.Reduction(5L, "ABC", 52, 20, "Нет <звука>", 750L, 600L, true);
        when(queue.previewReduction(TG, 51, 52, 20, "Нет <звука>")).thenReturn(Optional.of(draft));
        bot.handle(reductionText("20% Нет <звука>"));
        assertThat(lastReply()).contains("ABC", "20%", "7,50\u00a0$ → 6\u00a0$", "при зачёте надбавок",
                "Нет &lt;звука&gt;").doesNotContain("Нет <звука>");
        verify(queue, never()).confirmReduction(anyLong(), anyLong(), anyLong());
        assertThat(ModerationCard.reductionKeyboard(draft).toString()).contains("apply:5:52", "cancel:5:52");
        when(queue.confirmReduction(5, TG, 52)).thenReturn(new ModerationQueue.Outcome(true, "Принято со снижением"));
        bot.handle(button("apply:5:52"));
        verify(client).answerCallback("cb-1", "Принято со снижением");
    }

    @Test
    void invalidReductionNeverTurnsIntoRejection() {
        for (String invalid : List.of("0 причина", "-5 причина", "100% причина", "20%", "15 " + "x".repeat(501))) {
            bot.handle(reductionText(invalid));
        }
        verifyNoInteractions(queue);
    }

    @Test
    void cancelReductionLeavesTheApplicationOpen() {
        when(queue.cancelReduction(5, TG, 52)).thenReturn(true);
        bot.handle(button("cancel:5:52"));
        verify(client).tryEditMessage(eq(CHAT), eq(MSG), contains("Снижение отменено"));
        verify(queue, never()).decide(anyLong(), anyLong(), any(), any());
    }

    @Test
    void repeatedConfirmationCannotOverwriteTheResultOrSendAnExtraMessage() {
        when(queue.confirmReduction(5L, TG, 52L))
                .thenReturn(new ModerationQueue.Outcome(true, "Принято со снижением"))
                .thenReturn(ModerationQueue.Outcome.fail("Подтверждение устарело"));
        when(client.tryEditMessage(CHAT, MSG, "Принято со снижением")).thenReturn(true);

        bot.handle(button("apply:5:52"));
        bot.handle(button("apply:5:52"));

        verify(client).tryEditMessage(CHAT, MSG, "Принято со снижением");
        verify(client, never()).tryEditMessage(CHAT, MSG, "Подтверждение устарело");
        verify(client).answerCallback("cb-1", "Подтверждение устарело");
        verify(client).editMarkup(CHAT, MSG, null);
        verify(client, never()).editMessage(anyLong(), anyLong(), anyString(), any());
        verify(client, never()).sendMessage(anyLong(), anyString(), any(), any());
    }

    @Test
    void skipWorksFromTheMainCardReasonsAndCurrentReductionPreview() {
        assertThat(ModerationCard.decisionKeyboard(5).toString()).contains("Пропустить", "skip:5");
        assertThat(ModerationCard.reasonsKeyboard(5).toString()).contains("skip:5");
        var draft = new ModerationQueue.Reduction(5, "APP", 52, 20, "Причина", 100, 80, false);
        assertThat(ModerationCard.reductionKeyboard(draft).toString()).contains("skipcut:5:52");
        when(queue.skip(5, TG, MSG, null)).thenReturn(new ModerationQueue.Outcome(true, "Возвращено"));
        bot.handle(button("skip:5"));
        verify(client).answerCallback("cb-1", "Возвращено");
        when(queue.skip(5, TG, MSG, 52L)).thenReturn(new ModerationQueue.Outcome(true, "Пропущено"));
        bot.handle(button("skipcut:5:52"));
        verify(client).tryEditMessage(CHAT, MSG, "Пропущено");
        verify(queue, never()).decide(anyLong(), anyLong(), any(), any());
        verify(queue, never()).confirmReduction(anyLong(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("«Принять» — решение и всплывашка")
    void approveButton() {
        when(queue.decide(5L, TG, ApplicationStatus.APPROVED, null)).thenReturn(new ModerationQueue.Outcome(true, "Принято"));
        bot.handle(button("ok:5"));
        verify(client).answerCallback("cb-1", "Принято");
    }

    @Test
    @DisplayName("«Отклонить» — под карточкой появляются причины")
    void rejectButtonShowsReasons() {
        when(queue.resetInput(5L, TG)).thenReturn(true);
        bot.handle(button("no:5"));
        verify(client).editMarkup(CHAT, MSG, ModerationCard.reasonsKeyboard(5L));
        verify(client).answerCallback("cb-1", "Выберите причину — её увидит креатор");
    }

    @Test
    @DisplayName("«Отклонить» по закрытой заявке — «Заявка уже закрыта»")
    void rejectButtonOnClosed() {
        bot.handle(button("no:5"));
        verify(client, never()).editMarkup(anyLong(), anyLong(), any());
        verify(client).answerCallback("cb-1", "Заявка уже закрыта");
    }

    @Test
    @DisplayName("Готовая причина — отказ с её текстом")
    void readyReason() {
        when(queue.decide(5L, TG, ApplicationStatus.REJECTED, ModerationCard.REASONS.get(1)))
                .thenReturn(new ModerationQueue.Outcome(true, "Отклонено"));
        bot.handle(button("rj:5:1"));
        verify(client).answerCallback("cb-1", "Отклонено");
    }

    @Test
    @DisplayName("Причины с таким номером нет или кнопка битая")
    void unknownReasonOrBrokenButton() {
        bot.handle(button("rj:5:99"));
        verify(client).answerCallback("cb-1", "Причина не найдена");
        bot.handle(button("rj:5"));
        bot.handle(button("ok:abc"));
        verify(client, org.mockito.Mockito.times(2)).answerCallback("cb-1", "Кнопка устарела");
        verify(queue, never()).decide(anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("«Своя причина» — бот просит написать её ответом")
    void customReasonButton() {
        when(queue.ownsActive(5L, TG)).thenReturn(true);
        when(client.sendMessage(eq(CHAT), contains("Напишите причину отказа"), any(), eq(MSG)))
                .thenReturn(json("{\"message_id\":51}"));
        when(queue.beginRejection(5L, TG, 51L)).thenReturn(true);
        bot.handle(button("rt:5"));
        verify(queue).beginRejection(5L, TG, 51L);
        verify(client).answerCallback("cb-1", null);
        verify(client).sendMessage(eq(CHAT), contains("Напишите причину отказа"),
                eq(Map.of("force_reply", true, "input_field_placeholder", "Причина отказа")), eq(MSG));
    }

    @Test
    @DisplayName("«Своя причина» по закрытой заявке")
    void customReasonButtonOnClosed() {
        bot.handle(button("rt:5"));
        verify(client).answerCallback("cb-1", "Заявка уже закрыта");
    }

    @Test
    @DisplayName("«Назад» — снова «Принять / Отклонить»")
    void backButton() {
        when(queue.resetInput(5L, TG)).thenReturn(true);
        bot.handle(button("bk:5"));
        verify(client).editMarkup(CHAT, MSG, ModerationCard.decisionKeyboard(5L));
        verify(client).answerCallback("cb-1", null);

        org.mockito.Mockito.clearInvocations(client);
        when(queue.resetInput(6L, TG)).thenReturn(false);
        bot.handle(button("bk:6"));
        verify(client, never()).editMarkup(anyLong(), anyLong(), any());
        verify(client).answerCallback("cb-1", null);
    }

    // ───────── настройка часов ─────────

    @Test
    @DisplayName("Выбор пояса сохраняется и предлагает час начала")
    void timezoneButton() {
        moderator.setUtcOffset(null);
        bot.handle(button("tz:+03:00"));
        assertThat(moderator.getUtcOffset()).isEqualTo("+03:00");
        verify(client).editMessage(eq(CHAT), eq(MSG), contains("UTC+3 · Москва"), eq(ModerationBot.fromHoursKeyboard()));
    }

    @Test
    @DisplayName("Кнопка пояса без значения — «Кнопка устарела», а не зависшая кнопка")
    void timezoneButtonWithoutValue() {
        bot.handle(button("tz"));
        verify(client).answerCallback("cb-1", "Кнопка устарела");
        verify(roster, never()).update(anyLong(), any());
    }

    @Test
    @DisplayName("Неизвестный пояс не сохраняется")
    void unknownTimezone() {
        bot.handle(button("tz:+13:00"));
        verify(client).answerCallback("cb-1", "Неизвестный пояс");
        verify(roster, never()).update(anyLong(), any());
    }

    @Test
    @DisplayName("Час начала — дальше выбор часа окончания")
    void fromHourButton() {
        bot.handle(button("hf:10"));
        verify(client).editMessage(CHAT, MSG, "С <b>10:00</b>. До какого часа?", ModerationBot.toHoursKeyboard(10));
        bot.handle(button("hf:24"));
        verify(client).answerCallback("cb-1", "Кнопка устарела");
    }

    @Test
    @DisplayName("Часы сохранены; без пояса — Москва по умолчанию")
    void saveHours() {
        moderator.setUtcOffset(null);
        bot.handle(button("ht:10:19"));
        assertThat(moderator.getWorkFrom()).isEqualTo(10);
        assertThat(moderator.getWorkTo()).isEqualTo(19);
        assertThat(moderator.getUtcOffset()).isEqualTo("+03:00");
        verify(client).answerCallback("cb-1", "Сохранено");
        assertThat(lastEdit()).contains("10:00–19:00 (UTC+3)");
    }

    @Test
    @DisplayName("Круглосуточно: сейчас рабочее время")
    void aroundTheClock() {
        bot.handle(button("h24"));
        assertThat(moderator.getWorkFrom()).isZero();
        assertThat(moderator.getWorkTo()).isZero();
        assertThat(moderator.getUtcOffset()).isEqualTo("+00:00");
        assertThat(lastEdit()).contains("круглосуточно", "Сейчас рабочее время");
    }

    @Test
    @DisplayName("Часы сохранены неактивному — подсказка про /on; вне окна — про начало окна")
    void saveHoursPausedOrOutside() {
        moderator.setPaused(true);
        bot.handle(button("h24"));
        assertThat(lastEdit()).contains("Сейчас вы неактивны");

        org.mockito.Mockito.clearInvocations(client);
        moderator.setPaused(false);
        int hour = Instant.now().atOffset(ZoneOffset.UTC).getHour();
        bot.handle(button("ht:" + (hour + 3) % 24 + ":" + (hour + 5) % 24));
        assertThat(lastEdit()).contains("Сейчас не ваше время");
    }

    @Test
    @DisplayName("Кнопки статуса: неактивен, активен, часы; неизвестная — просто гасим часики")
    void statusButtons() {
        bot.handle(button("ps"));
        assertThat(moderator.isPaused()).isTrue();
        assertThat(lastEdit()).contains("неактивны");

        org.mockito.Mockito.clearInvocations(client);
        bot.handle(button("go"));
        assertThat(moderator.isPaused()).isFalse();
        assertThat(lastEdit()).contains("активны");

        org.mockito.Mockito.clearInvocations(client);
        bot.handle(button("hr"));
        verify(client).editMessage(CHAT, MSG, "Ваш часовой пояс:", ModerationBot.zonesKeyboard());

        org.mockito.Mockito.clearInvocations(client);
        bot.handle(button("zz"));
        verify(client).answerCallback("cb-1", null);
        verify(client, never()).editMessage(anyLong(), anyLong(), anyString(), any());
    }

    // ───────── разметка и устойчивость ─────────

    @Test
    @DisplayName("Пояса — по два в ряд, часы начала — по шесть плюс «Круглосуточно»")
    @SuppressWarnings("unchecked")
    void keyboards() {
        List<List<Map<String, Object>>> zones = (List<List<Map<String, Object>>>) ModerationBot.zonesKeyboard().get("inline_keyboard");
        assertThat(zones).hasSize(6).allSatisfy(row -> assertThat(row).hasSize(2));
        assertThat(zones.get(0).get(1).get("callback_data")).isEqualTo("tz:+03:00");
        List<List<Map<String, Object>>> from = (List<List<Map<String, Object>>>) ModerationBot.fromHoursKeyboard().get("inline_keyboard");
        assertThat(from).hasSize(5);
        assertThat(from.get(4).get(0).get("callback_data")).isEqualTo("h24");
    }

    @Test
    @DisplayName("Ошибка при обработке не роняет бота; пустое обновление игнорируется")
    void handleSurvivesErrors() {
        when(roster.access(anyLong(), any(), any(), anyLong())).thenThrow(new IllegalStateException("база"));
        bot.handle(text("/start"));
        bot.handle(json("{\"update_id\": 9}"));
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Повтор того же update_id от Telegram обрабатывается один раз")
    void duplicateUpdateHandledOnce() {
        JsonNode update = text("/help");
        bot.accept(update);
        bot.accept(update);
        verify(client, timeout(5000)).sendMessage(eq(CHAT), contains("Как это работает"), isNull(), isNull());
        verify(roster).access(TG, "ivan_moder", "Иван Петров", CHAT);
    }

    @Test
    @DisplayName("Бот остановлен — обновление отбрасывается без ошибки")
    void stoppedBotDropsUpdates() {
        bot.stop();
        bot.accept(text("/help"));
        verifyNoInteractions(roster, client);
    }
}
