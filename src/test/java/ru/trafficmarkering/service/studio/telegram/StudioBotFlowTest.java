package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.dto.studio.StudioJobDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.studio.StudioChatDraft;
import ru.trafficmarkering.model.studio.StudioJob;
import ru.trafficmarkering.model.studio.StudioJobOrigin;
import ru.trafficmarkering.model.studio.StudioJobStatus;
import ru.trafficmarkering.model.studio.StudioProfile;
import ru.trafficmarkering.model.studio.StudioTemplate;
import ru.trafficmarkering.repository.StudioChatDraftRepository;
import ru.trafficmarkering.repository.StudioJobRepository;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService;
import ru.trafficmarkering.service.studio.StudioException;
import ru.trafficmarkering.service.studio.StudioService;
import ru.trafficmarkering.service.studio.StudioSettings;
import ru.trafficmarkering.service.studio.StudioStorage;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Сценарии бота студии: команды, видео из чата, черновики выбора режима и кнопки под сообщениями.
 * Telegram — мок: проверяем, какие сообщения и кнопки бот отправляет в ответ на обновление.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StudioBotFlowTest {

    private static final String STUDIO_URL = "https://dev.getoffer.now/app/studio";
    private static final String APP_URL = "https://dev.getoffer.now/app";

    private final ObjectMapper json = new ObjectMapper();

    @Mock private TelegramClient client;
    @Mock private StudioService studio;
    @Mock private TrafficLinkService traffic;
    @Mock private StudioNotifier notifier;
    @Mock private StudioStorage storage;
    @Mock private StudioProfileRepository profiles;
    @Mock private StudioChatDraftRepository drafts;
    @Mock private StudioJobRepository jobs;
    @Mock private UserRepository users;
    @Mock private TelegramAuthService authService;

    private StudioBot bot;
    private final User creator = User.builder().id(7L).role(Role.CREATOR).name("Аня").username("anya@example.com").build();
    private final User customer = User.builder().id(8L).role(Role.CUSTOMER).name("Босс <1>").username("boss@example.com").build();
    private final StudioProfile profile = StudioProfile.builder().userId(7L).telegramId(555L).build();

    @BeforeEach
    void setUp() {
        bot = new StudioBot(client, studio, notifier, storage, profiles, drafts, jobs, users, new StudioProperties(),
                "https://dev.getoffer.now/", new TelegramAuthBot(client, authService), traffic,
                org.mockito.Mockito.mock(ru.trafficmarkering.brand.bot.BrandBot.class));
        when(users.findById(7L)).thenReturn(Optional.of(creator));
        when(users.findById(8L)).thenReturn(Optional.of(customer));
        when(drafts.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(studio.profile(7L)).thenReturn(profile);
        when(studio.remaining(any())).thenReturn(3);
    }

    // ───────── помощники ─────────

    private void linkedAs(long userId) {
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.of(StudioProfile.builder().userId(userId).telegramId(555L).build()));
    }

    private JsonNode message(String extra) throws Exception {
        return json.readTree("{\"update_id\":1,\"message\":{\"message_id\":10,\"chat\":{\"id\":555,\"type\":\"private\"},"
                + "\"from\":{\"id\":555,\"username\":\"anya\"}," + extra + "}}");
    }

    private JsonNode text(String text) throws Exception {
        return message("\"text\":" + json.writeValueAsString(text));
    }

    private JsonNode callback(String data) throws Exception {
        return json.readTree("{\"update_id\":2,\"callback_query\":{\"id\":\"cb\",\"data\":" + json.writeValueAsString(data)
                + ",\"from\":{\"id\":555},\"message\":{\"message_id\":3,\"chat\":{\"id\":555}}}}");
    }

    private JsonNode callbackWithoutMessage(String data) throws Exception {
        return json.readTree("{\"update_id\":2,\"callback_query\":{\"id\":\"cb\",\"data\":" + json.writeValueAsString(data)
                + ",\"from\":{\"id\":555}}}");
    }

    record Sent(String text, List<String> buttons, Long replyTo) {}

    /** Последнее сообщение в чат 555 */
    private Sent lastSent() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Long> replyTo = ArgumentCaptor.forClass(Long.class);
        verify(client, atLeastOnce()).sendMessage(eq(555L), text.capture(), markup.capture(), replyTo.capture());
        return new Sent(text.getValue(), TelegramAuthBotTest.buttons(markup.getValue()), replyTo.getValue());
    }

    /** Последняя правка сообщения 3 */
    private Sent lastEdit() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client, atLeastOnce()).editMessage(eq(555L), eq(3L), text.capture(), markup.capture());
        return new Sent(text.getValue(), TelegramAuthBotTest.buttons(markup.getValue()), null);
    }

    private static StudioJobDTO dto(UUID id, String status, String filename) {
        return dto(id, status, filename, 0, null, null, null, null, null, null);
    }

    private static StudioJobDTO dto(UUID id, String status, String filename, int progress, Long queue, String error,
                                    String presetName, Long size, String url, Instant retryUntil) {
        return new StudioJobDTO(id, status, "TELEGRAM", filename, progress, queue, error, null, null, presetName, null,
                size, url, null, retryUntil, null, false, null, null, null);
    }

    private static StudioTemplate template(String name) {
        return StudioTemplate.builder().id(UUID.randomUUID()).userId(7L).name(name).settings("{}").build();
    }

    private StudioChatDraft draft(Long userId, Instant createdAt) {
        StudioChatDraft draft = StudioChatDraft.builder().id(UUID.randomUUID()).userId(userId).chatId(555L).messageId(10L)
                .fileId("F9").filename("clip.mp4").createdAt(createdAt).build();
        when(drafts.findById(draft.getId())).thenReturn(Optional.of(draft));
        return draft;
    }

    // ───────── команды без привязки ─────────

    @Test
    void idCommandAnswersTelegramId() throws Exception {
        bot.handle(text("/id"));

        assertThat(lastSent().text()).isEqualTo("Ваш Telegram ID: <code>555</code>");
        verify(profiles, never()).findByTelegramId(anyLong());
    }

    @Test
    void captionWorksLikeText() throws Exception {
        bot.handle(message("\"caption\":\"  /ID  \""));

        assertThat(lastSent().text()).contains("<code>555</code>");
    }

    @Test
    void loginCommandSendsLoginLink() throws Exception {
        when(authService.openFromBot(any(), isNull())).thenReturn(new TelegramAuthService.BotStep(
                TelegramAuthService.Step.LOGIN_LINK, "A1", creator, null, "https://dev.getoffer.now/login?t=1", null));

        bot.handle(text("/login"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("Вы вошли как <b>Аня</b>");
        assertThat(sent.buttons()).contains("🔐 Войти в браузере|https://dev.getoffer.now/login?t=1");
    }

    @Test
    void linkCodeForCreatorOffersStudio() throws Exception {
        when(studio.confirmTelegramLink("link_x", 555L, "anya")).thenReturn(7L);

        bot.handle(text("/start link_x"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("Telegram привязан к аккаунту <b>Аня</b>", "Пришлите видео до 20 МБ");
        assertThat(sent.buttons()).containsExactly("🎬 Видео-студия|" + STUDIO_URL);
    }

    @Test
    void linkCodeForCustomerPromisesNotifications() throws Exception {
        when(studio.confirmTelegramLink("link_x", 555L, "anya")).thenReturn(8L);

        bot.handle(text("/start link_x"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("<b>Босс &lt;1&gt;</b>", "уведомления о роликах");
        assertThat(sent.buttons()).containsExactly("📱 Открыть Offer|" + APP_URL);
    }

    @Test
    void badLinkCodeIsExplained() throws Exception {
        when(studio.confirmTelegramLink("link_x", 555L, "anya")).thenThrow(new StudioException("Код <устарел>"));

        bot.handle(text("/start link_x"));

        Sent sent = lastSent();
        assertThat(sent.text()).isEqualTo("Код &lt;устарел&gt;");
        assertThat(sent.buttons()).containsExactly("📱 Открыть Offer|" + APP_URL);
    }

    // ───────── рекламодатель ─────────

    @Test
    void customerAccountShowsEmail() throws Exception {
        linkedAs(8L);

        bot.handle(text("/account"));

        assertThat(lastSent().text()).isEqualTo("Telegram привязан к аккаунту <b>Босс &lt;1&gt;</b> (boss@example.com).\n"
                + "Отвязать можно в профиле на сайте.");
    }

    @Test
    void telegramOnlyAccountHidesTechnicalLogin() throws Exception {
        customer.setUsername("tg:555");
        linkedAs(8L);

        bot.handle(text("/account"));

        assertThat(lastSent().text()).doesNotContain("tg:555").doesNotContain("(");
    }

    @Test
    void customerTextGetsWelcomeWithoutVideoNote() throws Exception {
        linkedAs(8L);

        bot.handle(text("привет"));

        Sent sent = lastSent();
        assertThat(sent.text()).startsWith("<b>Offer</b> — Босс &lt;1&gt;").doesNotContain("Монтаж видео доступен");
        assertThat(sent.buttons()).containsExactly("📱 Открыть Offer|" + APP_URL, "Бренд-аккаунты|ba:menu", "🔐 Войти в браузере|al");
    }

    // ───────── креатор: команды ─────────

    @Test
    void startShowsActiveTemplateAndRemainingTasks() throws Exception {
        linkedAs(7L);
        StudioTemplate active = template("Мой <шаблон>");
        profile.setActiveTemplateId(active.getId());
        when(studio.ownTemplates(7L)).thenReturn(List.of(template("Другой"), active));

        bot.handle(text("/start"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("Автошаблон: «Мой &lt;шаблон&gt;»", "до 20 МБ", "Сегодня осталось задач: 3");
        assertThat(sent.buttons()).containsExactly("📱 Открыть Offer|" + APP_URL, "Бренд-аккаунты|ba:menu", "🔐 Войти в браузере|al",
                "🎬 Видео-студия|" + STUDIO_URL);
    }

    @Test
    void adminHelpHasNoLimitAndUnknownTemplateIsOff() throws Exception {
        creator.setRole(Role.ADMIN);
        linkedAs(7L);
        profile.setActiveTemplateId(UUID.randomUUID());
        when(studio.ownTemplates(7L)).thenReturn(List.of(template("Чужой")));

        bot.handle(text("/help"));

        assertThat(lastSent().text()).contains("Автошаблон: выключен", "Сегодня осталось задач: без лимита");
        verify(studio, never()).remaining(any());
    }

    @Test
    void unknownTextExplainsWhatToDo() throws Exception {
        linkedAs(7L);

        bot.handle(text("что ты умеешь?"));

        assertThat(lastSent().text()).startsWith("Пришлите видео до 20 МБ").contains("/jobs", "/templates");
    }

    @Test
    void jobsShowsStatusesAndCancelButtons() throws Exception {
        linkedAs(7L);
        UUID queued = UUID.randomUUID();
        List<StudioJobDTO> all = List.of(
                dto(UUID.randomUUID(), "RUNNING", "run.mp4", 40, null, null, null, null, null, null),
                dto(queued, "QUEUED", "wait.mp4", 0, 2L, null, null, null, null, null),
                dto(UUID.randomUUID(), "QUEUED", "next.mp4", 0, 0L, null, null, null, null, null),
                dto(UUID.randomUUID(), "FAILED", "bad.mp4", 0, null, "кодек <h265>", null, null, null, null),
                dto(UUID.randomUUID(), "FAILED", "bad2.mp4"),
                dto(UUID.randomUUID(), "DONE", "x".repeat(50) + ".mp4"),
                dto(UUID.randomUUID(), "MYSTERY", "m.mp4"));
        when(studio.list(creator, "all", 6)).thenReturn(all);
        when(studio.list(creator, "active", 4)).thenReturn(List.of(all.get(0), all.get(1)));

        bot.handle(text("/jobs"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("<b>Ваши ролики</b>", "run.mp4 — Обработка 40%", "wait.mp4 — В очереди, перед вами 2",
                "next.mp4 — В очереди\n", "bad.mp4 — Ошибка: кодек &lt;h265&gt;", "bad2.mp4 — Ошибка\n",
                "x".repeat(39) + "… — Готово", "m.mp4 — MYSTERY", "Осталось задач сегодня: 3");
        assertThat(sent.buttons()).containsExactly("Отменить: wait.mp4|c:" + queued, "Обновить|q", "На сайте|" + STUDIO_URL);
    }

    @Test
    void emptyQueue() throws Exception {
        linkedAs(7L);
        when(studio.list(any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());

        bot.handle(text("/status"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("Пока пусто. Пришлите видео.");
        assertThat(sent.buttons()).containsExactly("Обновить|q", "На сайте|" + STUDIO_URL);
    }

    @Test
    void cancelLatestQueuedVideo() throws Exception {
        linkedAs(7L);
        StudioJob job = StudioJob.builder().id(UUID.randomUUID()).filename("a<b>.mp4").build();
        when(jobs.findByUserIdAndStatusInOrderByCreatedAtDesc(eq(7L), eq(List.of(StudioJobStatus.QUEUED)), any()))
                .thenReturn(List.of(job));

        bot.handle(text("/cancel"));

        verify(studio).cancel(creator, job.getId());
        assertThat(lastSent().text()).isEqualTo("Снято с очереди: a&lt;b&gt;.mp4");
    }

    @Test
    void cancelWithNothingQueued() throws Exception {
        linkedAs(7L);
        when(jobs.findByUserIdAndStatusInOrderByCreatedAtDesc(eq(7L), any(), any())).thenReturn(List.of());

        bot.handle(text("/cancel"));

        assertThat(lastSent().text()).isEqualTo("Ожидающих видео нет.");
        verify(studio, never()).cancel(any(), any());
    }

    @Test
    void latestShowsFullCard() throws Exception {
        linkedAs(7L);
        UUID id = UUID.randomUUID();
        when(studio.list(creator, "done", 1)).thenReturn(List.of(dto(id, "DONE", "done.mp4")));
        when(studio.get(creator, id)).thenReturn(dto(id, "DONE", "done.mp4", 100, null, null, "Эмбер", 12_345_678L,
                "https://s/done.mp4", Instant.now().plusSeconds(60)));

        bot.handle(text("/latest"));

        Sent sent = lastSent();
        assertThat(sent.text()).isEqualTo("<b>done.mp4</b>\nГотово\nФон: Эмбер\nРазмер: 12.3 МБ");
        assertThat(sent.buttons()).containsExactly("Скачать MP4|https://s/done.mp4", "Прислать в чат|s:" + id,
                "Повторить|r:" + id, "В 720p|r7:" + id);
    }

    @Test
    void latestWithoutDoneVideos() throws Exception {
        linkedAs(7L);
        when(studio.list(creator, "done", 1)).thenReturn(List.of());

        bot.handle(text("/latest"));

        assertThat(lastSent().text()).isEqualTo("Готовых роликов пока нет.");
    }

    @Test
    void historyListsJobsAsButtons() throws Exception {
        linkedAs(7L);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        when(studio.list(creator, "all", 8)).thenReturn(List.of(dto(a, "EXPIRED", "old.mp4"), dto(b, "ODD", "y".repeat(40))));

        bot.handle(text("/history"));

        Sent sent = lastSent();
        assertThat(sent.text()).isEqualTo("<b>История</b> — выберите ролик:");
        assertThat(sent.buttons()).containsExactly("old.mp4 · Файл удалён|j:" + a, "y".repeat(27) + "… · ODD|j:" + b);
    }

    @Test
    void emptyHistory() throws Exception {
        linkedAs(7L);
        when(studio.list(creator, "all", 8)).thenReturn(List.of());

        bot.handle(text("/history"));

        assertThat(lastSent().text()).isEqualTo("История пуста.");
    }

    @Test
    void templatesWithActiveAndFavorite() throws Exception {
        linkedAs(7L);
        StudioTemplate a = template("Основной");
        StudioTemplate b = template("Запасной");
        profile.setActiveTemplateId(a.getId());
        profile.setFavoriteTemplateId(b.getId());
        when(studio.ownTemplates(7L)).thenReturn(List.of(a, b));

        bot.handle(text("/templates"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("Сейчас: «Основной»");
        assertThat(sent.buttons()).containsExactly("✓ Основной|a:" + a.getId(), "☆|f:" + a.getId(),
                "Запасной|a:" + b.getId(), "★|f:" + b.getId(), "Выключить автошаблон|a:off", "Шаблоны на сайте|" + STUDIO_URL);
    }

    @Test
    void templatesWithoutActive() throws Exception {
        linkedAs(7L);
        StudioTemplate a = template("Основной");
        when(studio.ownTemplates(7L)).thenReturn(List.of(a));

        bot.handle(text("/templates@Offer_Bot"));

        Sent sent = lastSent();
        assertThat(sent.text()).endsWith("Сейчас: выключен");
        assertThat(sent.buttons()).doesNotContain("Выключить автошаблон|a:off");
    }

    @Test
    void noTemplatesYet() throws Exception {
        linkedAs(7L);
        when(studio.ownTemplates(7L)).thenReturn(List.of());

        bot.handle(text("/templates"));

        Sent sent = lastSent();
        assertThat(sent.text()).startsWith("Шаблонов пока нет.");
        assertThat(sent.buttons()).containsExactly("Шаблоны на сайте|" + STUDIO_URL);
    }

    @Test
    void accountCommandForCreator() throws Exception {
        linkedAs(7L);

        bot.handle(text("/account"));

        assertThat(lastSent().text()).contains("<b>Аня</b> (anya@example.com)");
    }

    // ───────── видео ─────────

    @Test
    void videoWithAutoTemplateIsImportedAndQueued() throws Exception {
        linkedAs(7L);
        StudioTemplate active = template("Авто");
        profile.setActiveTemplateId(active.getId());
        when(studio.template(7L, active.getId())).thenReturn(active);
        StudioJob first = StudioJob.builder().id(UUID.randomUUID()).build();
        when(studio.enqueueFromTemplate(eq(creator), eq(active), eq("clip.mp4"), anyString(), any()))
                .thenReturn(List.of(first, StudioJob.builder().id(UUID.randomUUID()).build()));
        UUID firstId = UUID.randomUUID();
        when(studio.toDTO(first)).thenReturn(dto(firstId, "QUEUED", "clip.mp4", 0, 0L, null, null, null, null, null));

        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000,\"file_name\":\"clip.mp4\"}"));

        verify(client).download(eq("F1"), any(), eq(20_000_000L));
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).upload(any(java.nio.file.Path.class), key.capture(), eq("video/mp4"));
        assertThat(key.getValue()).matches("studio/uploads/7/[0-9a-f-]{36}\\.mp4");
        ArgumentCaptor<StudioService.Delivery> delivery = ArgumentCaptor.forClass(StudioService.Delivery.class);
        verify(studio).enqueueFromTemplate(eq(creator), eq(active), eq("clip.mp4"), eq(key.getValue()), delivery.capture());
        assertThat(delivery.getValue()).isEqualTo(new StudioService.Delivery(StudioJobOrigin.TELEGRAM, 555L, 10L));
        Sent sent = lastSent();
        assertThat(sent.text()).isEqualTo("Принято по шаблону «Авто» — пакет из 2 MP4. Начинаю обработку.\n"
                + "Готовое видео придёт в этот чат.");
        assertThat(sent.buttons()).containsExactly("Статус|j:" + firstId, "Отменить|c:" + firstId);
        assertThat(sent.replyTo()).isEqualTo(10L);
        verify(drafts, never()).save(any());
    }

    @Test
    void autoTemplateGoneIsReported() throws Exception {
        linkedAs(7L);
        UUID active = UUID.randomUUID();
        profile.setActiveTemplateId(active);
        when(studio.template(7L, active)).thenThrow(new StudioException("Шаблон не найден"));

        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000}"));

        Sent sent = lastSent();
        assertThat(sent.text()).isEqualTo("Шаблон не найден");
        assertThat(sent.replyTo()).isEqualTo(10L);
        verify(client, never()).download(any(), any(), anyLong());
    }

    @Test
    void chooseCaptionOffersModesEvenWithAutoTemplate() throws Exception {
        linkedAs(7L);
        profile.setActiveTemplateId(UUID.randomUUID());
        when(studio.ownTemplates(7L)).thenReturn(List.of());

        bot.handle(message("\"caption\":\"/choose\",\"video\":{\"file_id\":\"F1\",\"file_size\":1000}"));

        Sent sent = lastSent();
        assertThat(sent.text()).contains("Как смонтировать <b>telegram-video.mp4</b>?");
        verify(studio, never()).template(anyLong(), any());
        verify(client, never()).download(any(), any(), anyLong());
    }

    @Test
    void draftKeyboardPutsFavoriteFirstAndLimitsTemplates() throws Exception {
        linkedAs(7L);
        List<StudioTemplate> templates = IntStream.range(0, 7).mapToObj(i -> template("Шаблон " + i)).toList();
        StudioTemplate favorite = template("Любимый шаблон с очень-очень длинным названием для кнопки");
        profile.setFavoriteTemplateId(favorite.getId());
        when(studio.ownTemplates(7L)).thenReturn(java.util.stream.Stream.concat(templates.stream(), java.util.stream.Stream.of(favorite)).toList());

        bot.handle(message("\"video_note\":{\"file_id\":\"N1\",\"file_size\":1000}"));

        ArgumentCaptor<StudioChatDraft> saved = ArgumentCaptor.forClass(StudioChatDraft.class);
        verify(drafts).save(saved.capture());
        StudioChatDraft draft = saved.getValue();
        assertThat(draft.getFilename()).isEqualTo("video-note.mp4");
        assertThat(draft.getFileId()).isEqualTo("N1");
        assertThat(draft.getUserId()).isEqualTo(7L);
        assertThat(draft.getMessageId()).isEqualTo(10L);
        String prefix = "d:" + draft.getId() + ":";
        Sent sent = lastSent();
        assertThat(sent.text()).contains("Как смонтировать <b>video-note.mp4</b>?", "30 минут");
        assertThat(sent.buttons()).containsExactly(
                "★ Любимый шаблон с очень-очень длинным на…|" + prefix + "t:" + StudioBot.shortId(favorite.getId()),
                "Шаблон 0|" + prefix + "t:" + StudioBot.shortId(templates.get(0).getId()),
                "Шаблон 1|" + prefix + "t:" + StudioBot.shortId(templates.get(1).getId()),
                "Шаблон 2|" + prefix + "t:" + StudioBot.shortId(templates.get(2).getId()),
                "Шаблон 3|" + prefix + "t:" + StudioBot.shortId(templates.get(3).getId()),
                "Шаблон 4|" + prefix + "t:" + StudioBot.shortId(templates.get(4).getId()),
                "720p · исходный кадр|" + prefix + "q:small", "Сжать до 25 МБ|" + prefix + "q:compact",
                "9:16 · размытый фон|" + prefix + "q:vertical", "9:16 · видео в круге|" + prefix + "q:circle",
                "Настроить на сайте|" + STUDIO_URL);
    }

    @Test
    void animationAndVideoDocumentAreVideos() throws Exception {
        assertThat(StudioBot.videoOf(json.readTree("{\"animation\":{\"file_id\":\"A\"}}")).path("file_id").asText()).isEqualTo("A");
        assertThat(StudioBot.videoOf(json.readTree("{\"document\":{\"file_id\":\"D\",\"mime_type\":\"video/quicktime\"}}"))
                .path("file_id").asText()).isEqualTo("D");
        assertThat(StudioBot.videoOf(json.readTree("{\"document\":{\"file_id\":\"P\",\"mime_type\":\"application/pdf\"}}"))).isNull();
        assertThat(StudioBot.videoOf(json.readTree("{\"document\":{\"file_id\":\"X\"}}"))).isNull();
        assertThat(StudioBot.videoOf(json.readTree("{\"text\":\"hi\"}"))).isNull();
    }

    @Test
    void pdfDocumentIsNotTakenForVideo() throws Exception {
        linkedAs(7L);

        bot.handle(message("\"document\":{\"file_id\":\"P\",\"mime_type\":\"application/pdf\"}"));

        assertThat(lastSent().text()).startsWith("Пришлите видео до 20 МБ");
        verify(drafts, never()).save(any());
    }

    @Test
    void dailyLimitStopsBeforeDownload() throws Exception {
        linkedAs(7L);
        StudioTemplate active = template("Авто");
        profile.setActiveTemplateId(active.getId());
        when(studio.template(7L, active.getId())).thenReturn(active);
        when(studio.remaining(creator)).thenReturn(0);

        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000}"));

        assertThat(lastSent().text()).isEqualTo("Дневной лимит исчерпан. Он обновится в 00:00 UTC.");
        verify(client, never()).download(any(), any(), anyLong());
        verify(storage, never()).upload(any(java.nio.file.Path.class), anyString(), anyString());
    }

    private void autoTemplate() {
        linkedAs(7L);
        StudioTemplate active = template("Авто");
        profile.setActiveTemplateId(active.getId());
        when(studio.template(7L, active.getId())).thenReturn(active);
    }

    @Test
    void telegramSaysFileTooBigDuringDownload() throws Exception {
        autoTemplate();
        doThrow(new TelegramClient.TelegramException(413, "too large")).when(client).download(any(), any(), anyLong());

        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000}"));

        Sent sent = lastSent();
        assertThat(sent.text()).startsWith("Telegram не передаёт ботам видео больше 20 МБ").contains("до 80 МБ");
        assertThat(sent.buttons()).containsExactly("🎬 Загрузить в студию|" + STUDIO_URL);
        verify(storage).delete(org.mockito.ArgumentMatchers.startsWith("studio/uploads/7/"));
        verify(client, times(1)).download(any(), any(), anyLong());
    }

    @Test
    void missingFileIsNotRetried() throws Exception {
        autoTemplate();
        doThrow(new TelegramClient.TelegramException(404, "Not Found")).when(client).download(any(), any(), anyLong());

        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000}"));

        assertThat(lastSent().text()).isEqualTo("Не удалось получить видео из Telegram. Пришлите его ещё раз.");
        verify(client, times(1)).download(any(), any(), anyLong());
        verify(storage).delete(anyString());
    }

    @Test
    void transientErrorRetryStopsWhenThreadInterrupted() throws Exception {
        autoTemplate();
        doThrow(new TelegramClient.TelegramException(502, "Bad Gateway")).when(client).download(any(), any(), anyLong());
        JsonNode update = message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000}");

        // прерванный поток не ждёт паузу между попытками: сон обрывается сразу
        Thread.currentThread().interrupt();
        boolean stillInterrupted;
        try {
            bot.handle(update);
        } finally {
            stillInterrupted = Thread.interrupted();
        }

        assertThat(stillInterrupted).isTrue();
        verify(client, times(1)).download(any(), any(), anyLong());
        assertThat(lastSent().text()).isEqualTo("Не удалось получить видео из Telegram. Пришлите его ещё раз.");
    }

    @Test
    void enqueueRefusalDeletesUploadedSource() throws Exception {
        autoTemplate();
        when(studio.enqueueFromTemplate(any(), any(), any(), anyString(), any()))
                .thenThrow(new StudioException("Слишком много активных задач"));

        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000}"));

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).upload(any(java.nio.file.Path.class), key.capture(), eq("video/mp4"));
        verify(storage).delete(key.getValue());
        assertThat(lastSent().text()).isEqualTo("Слишком много активных задач");
    }

    // ───────── кнопки ─────────

    @Test
    void buttonFromUnknownTelegramAsksToLogIn() throws Exception {
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.empty());

        bot.handle(callback("q"));

        verify(client).answerCallback("cb", "Сначала войдите: отправьте /login");
    }

    @Test
    void customerCannotUseStudioButtons() throws Exception {
        linkedAs(8L);

        bot.handle(callback("q"));

        verify(client).answerCallback("cb", "Монтаж видео доступен креаторам");
    }

    @Test
    void loginButtonIsHandledByAuthBot() throws Exception {
        when(authService.openFromBot(any(), isNull())).thenReturn(new TelegramAuthService.BotStep(
                TelegramAuthService.Step.LOGIN_LINK, "A1", creator, null, "https://x/l", null));

        bot.handle(callback("al"));

        verify(client).answerCallback("cb", null);
        verify(profiles, never()).findByTelegramId(anyLong());
    }

    @Test
    void refreshQueueEditsMessage() throws Exception {
        linkedAs(7L);
        when(studio.list(any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());

        bot.handle(callback("q"));
        bot.handle(callbackWithoutMessage("q"));

        verify(client, times(2)).answerCallback("cb", null);
        assertThat(lastEdit().text()).contains("Ваши ролики");
        verify(client, times(1)).editMessage(anyLong(), anyLong(), anyString(), any());
    }

    @Test
    void quickModeChoiceImportsDraftVideo() throws Exception {
        linkedAs(7L);
        StudioChatDraft draft = draft(7L, Instant.now());
        StudioJob job = StudioJob.builder().id(UUID.randomUUID()).build();
        when(studio.enqueue(eq(creator), eq("clip.mp4"), any(), eq(List.of()), any(), any(), isNull())).thenReturn(List.of(job));
        UUID jobId = UUID.randomUUID();
        when(studio.toDTO(job)).thenReturn(dto(jobId, "QUEUED", "clip.mp4", 0, 3L, null, null, null, null, null));

        bot.handle(callback("d:" + draft.getId() + ":q:vertical"));

        verify(client).answerCallback("cb", "Загружаю видео…");
        assertThat(lastEdit().text()).isEqualTo("<b>clip.mp4</b>: 9:16 · размытый фон");
        verify(client).download(eq("F9"), any(), anyLong());
        ArgumentCaptor<StudioSettings> settings = ArgumentCaptor.forClass(StudioSettings.class);
        ArgumentCaptor<StudioService.Inputs> inputs = ArgumentCaptor.forClass(StudioService.Inputs.class);
        verify(studio).enqueue(eq(creator), eq("clip.mp4"), settings.capture(), eq(List.of()), inputs.capture(),
                eq(new StudioService.Delivery(StudioJobOrigin.TELEGRAM, 555L, 10L)), isNull());
        assertThat(settings.getValue().getFormat()).isEqualTo("vertical");
        assertThat(settings.getValue().getBackground()).isEqualTo("blur");
        assertThat(inputs.getValue().sourceKey()).startsWith("studio/uploads/7/");
        Sent sent = lastSent();
        assertThat(sent.text()).isEqualTo("Принято. Перед вами в очереди: 3.\nГотовое видео придёт в этот чат.");
        assertThat(sent.replyTo()).isEqualTo(10L);
    }

    @Test
    void templateChoiceImportsDraftVideo() throws Exception {
        linkedAs(7L);
        StudioChatDraft draft = draft(7L, Instant.now());
        StudioTemplate other = template("Другой");
        StudioTemplate chosen = template("Выбранный");
        when(studio.ownTemplates(7L)).thenReturn(List.of(other, chosen));
        StudioJob job = StudioJob.builder().id(UUID.randomUUID()).build();
        when(studio.enqueueFromTemplate(eq(creator), eq(chosen), eq("clip.mp4"), anyString(), any())).thenReturn(List.of(job));
        when(studio.toDTO(job)).thenReturn(dto(UUID.randomUUID(), "QUEUED", "clip.mp4"));

        bot.handle(callbackWithoutMessage("d:" + draft.getId() + ":t:" + StudioBot.shortId(chosen.getId())));

        verify(client).answerCallback("cb", "Загружаю видео…");
        verify(client, never()).editMessage(anyLong(), anyLong(), anyString(), any());
        assertThat(lastSent().text()).startsWith("Принято по шаблону «Выбранный». Начинаю обработку.");
    }

    @Test
    void staleOrForeignDraftIsRejected() throws Exception {
        linkedAs(7L);
        StudioChatDraft expired = draft(7L, Instant.now().minus(Duration.ofMinutes(31)));
        StudioChatDraft foreign = draft(9L, Instant.now());

        bot.handle(callback("d:" + expired.getId() + ":q:small"));
        bot.handle(callback("d:" + foreign.getId() + ":q:small"));
        bot.handle(callback("d:" + UUID.randomUUID() + ":q:small"));

        verify(client, times(3)).answerCallback("cb", "Выбор устарел. Пришлите видео ещё раз.");
        verify(client, never()).download(any(), any(), anyLong());
    }

    @Test
    void unknownModeOrTemplateIsNotFound() throws Exception {
        linkedAs(7L);
        StudioChatDraft draft = draft(7L, Instant.now());
        when(studio.ownTemplates(7L)).thenReturn(List.of(template("A")));

        bot.handle(callback("d:" + draft.getId() + ":q:hyper"));
        bot.handle(callback("d:" + draft.getId() + ":t:000000000000"));
        bot.handle(callback("d:" + draft.getId() + ":x:small"));

        verify(client, times(3)).answerCallback("cb", "Шаблон не найден");
        verify(client, never()).download(any(), any(), anyLong());
    }

    @Test
    void malformedButtonsAreOutdated() throws Exception {
        linkedAs(7L);

        bot.handle(callback("d:broken"));
        bot.handle(callback("j:not-a-uuid"));

        verify(client, times(2)).answerCallback("cb", "Кнопка устарела");
        // Пустой ответ до разбора съел бы «Кнопка устарела»: Telegram показывает только первый ответ
        verify(client, never()).answerCallback("cb", null);
    }

    @Test
    void unknownButtonIsJustAcknowledged() throws Exception {
        linkedAs(7L);

        bot.handle(callback("zzz"));

        verify(client).answerCallback("cb", null);
        verify(client, never()).sendMessage(anyLong(), anyString(), any(), any());
    }

    @Test
    void jobCardIsEditedInPlace() throws Exception {
        linkedAs(7L);
        UUID id = UUID.randomUUID();
        when(studio.get(creator, id)).thenReturn(dto(id, "RUNNING", "r.mp4", 55, null, null, null, 10L, null, null));

        bot.handle(callback("j:" + id));

        Sent edit = lastEdit();
        assertThat(edit.text()).isEqualTo("<b>r.mp4</b>\nОбработка 55%");
        assertThat(edit.buttons()).containsExactly("Обновить|j:" + id, "Отменить|c:" + id);
    }

    @Test
    void cancelButtonCancelsAndRefreshesCard() throws Exception {
        linkedAs(7L);
        UUID id = UUID.randomUUID();
        when(studio.get(creator, id)).thenReturn(dto(id, "CANCELLED", "c.mp4"));

        bot.handle(callback("c:" + id));

        verify(studio).cancel(creator, id);
        verify(client).answerCallback("cb", "Задача отменена");
        Sent edit = lastEdit();
        assertThat(edit.text()).isEqualTo("<b>c.mp4</b>\nОтменено");
        assertThat(edit.buttons()).isEmpty();
    }

    @Test
    void cancelRefusedByServiceIsShownInAnswer() throws Exception {
        linkedAs(7L);
        UUID id = UUID.randomUUID();
        when(studio.cancel(creator, id)).thenThrow(new StudioException("Задача уже выполняется — " + "x".repeat(300)));

        bot.handle(callback("c:" + id));

        ArgumentCaptor<String> answer = ArgumentCaptor.forClass(String.class);
        verify(client).answerCallback(eq("cb"), answer.capture());
        assertThat(answer.getValue()).startsWith("Задача уже выполняется").hasSize(190).endsWith("…");
    }

    @Test
    void retryButtonsKeepOrLowerQuality() throws Exception {
        linkedAs(7L);
        UUID id = UUID.randomUUID();
        UUID created = UUID.randomUUID();
        when(studio.retry(eq(creator), eq(id), any())).thenReturn(dto(created, "QUEUED", "a.mp4", 0, 1L, null, null, null, null, null));

        bot.handle(callback("r:" + id));
        bot.handle(callback("r7:" + id));

        verify(studio).retry(creator, id, null);
        verify(studio).retry(creator, id, "720");
        verify(client, times(2)).answerCallback("cb", "Повтор поставлен в очередь");
        Sent sent = lastSent();
        assertThat(sent.text()).isEqualTo("Повтор принят. Перед вами в очереди: 1.\nГотовое видео придёт в этот чат.");
        assertThat(sent.buttons()).containsExactly("Статус|j:" + created);
    }

    @Test
    void sendToChatButtonDeliversExistingVideo() throws Exception {
        linkedAs(7L);
        UUID id = UUID.randomUUID();
        StudioJob job = StudioJob.builder().id(id).build();
        when(studio.own(creator, id)).thenReturn(job);

        bot.handle(callback("s:" + id));

        verify(client).answerCallback("cb", "Отправляю…");
        verify(notifier).sendExisting(job, 555L);
    }

    @Test
    void autoTemplateButtonsToggle() throws Exception {
        linkedAs(7L);
        UUID id = UUID.randomUUID();
        when(studio.ownTemplates(7L)).thenReturn(List.of());

        bot.handle(callback("a:" + id));
        bot.handle(callback("a:off"));
        bot.handle(callbackWithoutMessage("a:off"));

        verify(studio).setActiveTemplate(creator, id, false);
        verify(studio, times(2)).setActiveTemplate(creator, null, false);
        verify(client).answerCallback("cb", "Автошаблон включён");
        verify(client, times(2)).answerCallback("cb", "Автошаблон выключен");
        verify(client, times(2)).editMessage(eq(555L), eq(3L), contains("Шаблонов пока нет"), any());
    }

    @Test
    void favoriteButtonToggles() throws Exception {
        linkedAs(7L);
        UUID current = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        profile.setFavoriteTemplateId(current);
        when(studio.ownTemplates(7L)).thenReturn(List.of());

        bot.handle(callback("f:" + current));
        bot.handle(callbackWithoutMessage("f:" + other));

        verify(studio).setActiveTemplate(creator, null, true);
        verify(studio).setActiveTemplate(creator, other, true);
        verify(client).answerCallback("cb", "Убрано из избранного");
        verify(client).answerCallback("cb", "Шаблон в избранном");
        verify(client, times(1)).editMessage(anyLong(), anyLong(), anyString(), any());
    }

    // ───────── обвязка ─────────

    @Test
    void duplicateUpdatesAreDroppedAndFullStopRejectsNew() throws Exception {
        JsonNode first = json.readTree("{\"update_id\":100,\"message\":{\"message_id\":1,\"chat\":{\"id\":555,\"type\":\"private\"},"
                + "\"from\":{\"id\":555},\"text\":\"/id\"}}");
        JsonNode second = json.readTree("{\"update_id\":101,\"message\":{\"message_id\":2,\"chat\":{\"id\":555,\"type\":\"private\"},"
                + "\"from\":{\"id\":555},\"text\":\"/id\"}}");

        bot.accept(first);
        bot.accept(first);
        bot.accept(second);
        bot.stop();
        ThreadPoolExecutor executor = (ThreadPoolExecutor) ReflectionTestUtils.getField(bot, "executor");
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        verify(client, times(2)).sendMessage(eq(555L), contains("<code>555</code>"), isNull(), isNull());
        // после остановки новые обновления не принимаются, но и не роняют вебхук
        assertThatCode(() -> bot.accept(json.readTree("{\"update_id\":102,\"message\":{}}"))).doesNotThrowAnyException();
    }

    @Test
    void failuresInsideUpdateDoNotEscape() throws Exception {
        linkedAs(7L);
        when(studio.list(any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenThrow(new IllegalStateException("db down"));

        assertThatCode(() -> bot.handle(text("/jobs"))).doesNotThrowAnyException();
        assertThatCode(() -> bot.handle(json.readTree("{\"update_id\":5,\"edited_message\":{}}"))).doesNotThrowAnyException();
        verify(client, never()).sendMessage(anyLong(), anyString(), any(), any());
    }

    @Test
    void telegramRefusingMessageIsNotFatal() throws Exception {
        when(client.sendMessage(anyLong(), anyString(), any(), any()))
                .thenThrow(new TelegramClient.TelegramException(403, "Forbidden: bot was blocked by the user"));

        assertThatCode(() -> bot.handle(text("/id"))).doesNotThrowAnyException();
    }

    @Test
    void helpers() {
        assertThat(StudioBot.label("коротко", 10)).isEqualTo("коротко");
        assertThat(StudioBot.label("1234567890X", 10)).isEqualTo("123456789…");
        assertThat(StudioBot.shortId(UUID.fromString("12345678-9abc-def0-1234-56789abcdef0"))).isEqualTo("123456789abc");
        assertThat(StudioBot.StudioServiceNames.trim(null)).isEqualTo("telegram-video.mp4");
        assertThat(StudioBot.StudioServiceNames.trim("   ")).isEqualTo("telegram-video.mp4");
        assertThat(StudioBot.StudioServiceNames.trim(" a.mp4 ")).isEqualTo("a.mp4");
        assertThat(StudioBot.StudioServiceNames.trim("n".repeat(200))).hasSize(160);
        assertThat(StudioBot.QUICK_MODES.get("small").settings().getFormat()).isEqualTo(new StudioSettings().getFormat());
    }
}
