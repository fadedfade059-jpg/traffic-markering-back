package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.dto.application.ApplicationStatusUpdateRequestDTO;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.moderation.ModerationAssignment;
import ru.trafficmarkering.model.moderation.ModerationAssignment.Status;
import ru.trafficmarkering.model.moderation.ModerationTrial;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.ModerationAssignmentRepository;
import ru.trafficmarkering.repository.ModeratorRepository;
import ru.trafficmarkering.service.application.ApplicationService;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.RichDelivery;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.RichVideo;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Очередь модерации: раздача, просрочка, отправка в Telegram и решения менеджера — без базы и сети */
class ModerationQueueTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long TG = 100L;
    private static final long CHAT = TG;

    private final ModerationProperties properties = new ModerationProperties();
    private final ModerationTelegram telegram = mock(ModerationTelegram.class);
    private final TelegramClient client = mock(TelegramClient.class);
    private final ModerationVideoFetcher fetcher = mock(ModerationVideoFetcher.class);
    private final ModeratorRepository moderators = mock(ModeratorRepository.class);
    private final ModerationAssignmentRepository assignments = mock(ModerationAssignmentRepository.class);
    private final GetterApplication applications = mock(GetterApplication.class);
    private final ApplicationService applicationService = mock(ApplicationService.class);
    private final FileStorage fileStorage = mock(FileStorage.class);
    private final ModerationSessions sessions = mock(ModerationSessions.class);
    private ModerationQueue queue;

    /** Транзакция без базы: колбэк просто выполняется */
    static class DirectTx extends TransactionTemplate {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(new SimpleTransactionStatus());
        }
    }

    @BeforeEach
    void setUp() {
        when(telegram.client()).thenReturn(client);
        // фоновый kick() ничего не раздаёт, пока тест сам не включит бота
        when(telegram.enabled()).thenReturn(false);
        when(sessions.status(7L)).thenReturn(new ModerationSessions.Progress(false, 0, 0, 0));
        when(sessions.lockForAction(anyLong(), anyLong())).thenReturn(true);
        queue = new ModerationQueue(properties, telegram, fetcher, moderators, assignments, applications,
                applicationService, mock(CampaignAccrualService.class), fileStorage, new DirectTx(), sessions);
    }

    @AfterEach
    void tearDown() {
        queue.stop();
    }

    // ───────── фикстуры ─────────

    @Test
    void revisionAcceptsOnlyMatchingCurrentInputAndNeverDecidesOrReduces() {
        var app = application(UUID.randomUUID(), ApplicationStatus.PENDING);
        var a = assignment(moderator(), app.getId());
        when(assignments.findById(11L)).thenReturn(Optional.of(a));
        when(applications.getByIdForUpdate(app.getId())).thenReturn(Optional.of(app));
        assertThat(queue.openRevision(11, TG, 40)).isFalse();
        assertThat(queue.beginRevision(11, TG, 42, 53, "Покажите географию")).isTrue();
        assertThat(queue.beginRevision(11, TG, 42, 52, null)).isFalse();
        assertThat(queue.requestRevision(11, TG, 53, "Новый текст").done()).isFalse();
        assertThat(queue.cancelRevision(11, TG, 53)).isTrue();
        assertThat(queue.requestRevision(11, TG, 53, null).done()).isFalse();
        assertThat(queue.beginRevision(11, TG, 42, 55, null)).isTrue();
        assertThat(queue.requestRevision(11, TG, 55, null).done()).isFalse();
        assertThat(queue.requestRevision(11, TG, 55, "А".repeat(301)).done()).isFalse();
        assertThat(queue.requestRevision(11, TG, 54, "Старый текст").done()).isFalse();
        assertThat(queue.rejectReply(11, TG, 55, "Запрос").done()).isFalse();
        verifyNoInteractions(applicationService);
        assertThat(queue.requestRevision(11, TG, 55, " Запись целиком ").done()).isTrue();
        verify(applicationService).requestRevision(app.getId(), "Запись целиком");
        verifyNoMoreInteractions(applicationService);
        assertThat(a.getStatus()).isEqualTo(Status.REVISION);
        assertThat(a.getDecision()).isNull();
        assertThat(a.getPayoutReductionPercent()).isNull();
        assertThat(a.getInputPromptId()).isNull();
        assertThat(a.getReason()).isEqualTo("Запись целиком");
    }

    @Test
    void oldRecordingMayNotBeApprovedOrReturnedAgain() {
        var app = application(UUID.randomUUID(), ApplicationStatus.PENDING);
        app.setRevisionCount(1);
        var a = assignment(moderator(), app.getId());
        when(assignments.findById(11L)).thenReturn(Optional.of(a));
        when(applications.getByIdForUpdate(app.getId())).thenReturn(Optional.of(app));
        when(assignments.outdatedRecording(app.getId(), 0)).thenReturn(true);
        assertThat(queue.beginRevision(11, TG, 42, 53, "Страны")).isTrue();
        assertThat(queue.requestRevision(11, TG, 53, null).done()).isFalse();
        assertThat(queue.decide(11, TG, ApplicationStatus.APPROVED, null).done()).isFalse();
        assertThat(queue.skip(11, TG, 42, null).done()).isFalse();
        verifyNoInteractions(applicationService);
        assertThat(a.active()).isTrue();
    }

    private static Moderator moderator() {
        return Moderator.builder().id(7L).username("ivan_moder").telegramId(TG).chatId(CHAT)
                .utcOffset("+00:00").workFrom(0).workTo(0).build();
    }

    private static Application application(UUID id, ApplicationStatus status) {
        Campaign campaign = Campaign.builder().title("Летняя кампания").description("Снять обзор продукта")
                .ratePerThousandKopecks(15_000L).build();
        return Application.builder().id(id).publicId("A1B2C3D4").campaign(campaign)
                .creator(User.builder().name("Аня").build()).platform(Platform.TIKTOK)
                .videoUrl("https://www.tiktok.com/@anya/video/1").status(status).build();
    }

    private static ModerationAssignment assignment(Moderator moderator, UUID applicationId) {
        Instant now = Instant.now();
        return ModerationAssignment.builder().id(11L).applicationId(applicationId).applicationPublicId("A1B2C3D4")
                .moderator(moderator).status(Status.ACTIVE).chatId(CHAT).messageId(42L).withVideo(true)
                .assignedAt(now.minus(Duration.ofMinutes(5))).expiresAt(now.plus(Duration.ofMinutes(25))).build();
    }

    private static JsonNode message(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ModerationQueue.Claim claim(String fileId) {
        ModerationCard.Data card = ModerationCard.Data.of(application(UUID.randomUUID(), ApplicationStatus.PENDING), 0, null);
        return new ModerationQueue.Claim(11L, CHAT, ZoneOffset.UTC, card, Platform.TIKTOK,
                "https://www.tiktok.com/@anya/video/1", fileId, null, null);
    }

    /** Висящие заявки — только эта, свободных менеджеров нет: tick() лишь проверяет её */
    private void onlyReview(ModerationAssignment active) {
        when(telegram.enabled()).thenReturn(true);
        when(assignments.findByStatus(Status.ACTIVE)).thenReturn(List.of(active));
        when(assignments.findById(active.getId())).thenReturn(Optional.of(active));
    }

    // ───────── диспетчер: висящие заявки ─────────

    @Test
    @DisplayName("Бот не настроен — диспетчер ничего не трогает")
    void disabledBotDoesNothing() {
        queue.scheduled();
        verifyNoInteractions(assignments, moderators, client);
    }

    @Test
    @DisplayName("Креатор отозвал ролик — заявка снята, карточка удалена, менеджеру пояснение")
    void withdrawnApplicationCancelsAssignment() {
        ModerationAssignment active = assignment(moderator(), null);
        onlyReview(active);

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.CANCELLED);
        assertThat(active.getClosedAt()).isNotNull();
        verify(client, timeout(5000)).sendMessage(eq(CHAT), contains("Креатор отозвал ролик"), isNull(), isNull());
        verify(client).deleteMessage(CHAT, 42L);
    }

    @Test
    @DisplayName("Ролик решили на сайте — карточка с видео закрывается пометкой, без нового сообщения")
    void decidedOnSiteClosesVideoCard() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.APPROVED)));
        when(client.editCaption(eq(CHAT), eq(42L), anyString(), isNull())).thenReturn(false);

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.CANCELLED);
        ArgumentCaptor<String> caption = ArgumentCaptor.forClass(String.class);
        verify(client, timeout(5000)).editCaption(eq(CHAT), eq(42L), caption.capture(), isNull());
        assertThat(caption.getValue()).endsWith("ℹ️ Решено на сайте").doesNotContain("Ответьте до");
        // подпись не поменялась — хотя бы кнопки убираем
        verify(client, timeout(5000)).editMarkup(CHAT, 42L, null);
        verify(client, never()).sendMessage(anyLong(), anyString(), any(), any());
    }

    @Test
    @DisplayName("Ролик решили на сайте — текстовая карточка правится без кнопок")
    void decidedOnSiteClosesTextCard() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        active.setWithVideo(false);
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.REJECTED)));

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.CANCELLED);
        verify(client, timeout(5000)).editMarkup(CHAT, 42L, null);
        verify(client).tryEditMessage(eq(CHAT), eq(42L), contains("Решено на сайте"));
        verifyNoMoreInteractions(client);
    }

    @Test
    @DisplayName("Заявку решили на сайте, а карточка ещё не ушла — в Telegram ничего не удаляем")
    void decidedOnSiteBeforeSendTouchesNothing() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        active.setMessageId(null);
        active.setChatId(null);
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.APPROVED)));

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.CANCELLED);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Отозванный ролик без отправленной карточки — только пояснение менеджеру")
    void withdrawnBeforeSendOnlyNotifies() {
        ModerationAssignment active = assignment(moderator(), null);
        active.setMessageId(null);
        onlyReview(active);

        queue.tick();

        verify(client, timeout(5000)).sendMessage(eq(CHAT), contains("отозвал"), isNull(), isNull());
        verify(client, never()).deleteMessage(anyLong(), anyLong());
    }

    @Test
    @DisplayName("Заявка взята, но не ушла в Telegram за 10 минут — освобождается как FAILED")
    void unsentAssignmentFailsAfterTimeout() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        active.setMessageId(null);
        active.setAssignedAt(Instant.now().minus(Duration.ofMinutes(11)));
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Свежая неотправленная заявка ждёт отправки")
    void freshUnsentAssignmentWaits() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        active.setMessageId(null);
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.ACTIVE);
    }

    @Test
    @DisplayName("Время на заявку не вышло — она остаётся у менеджера")
    void holdNotExpiredKeepsAssignment() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.ACTIVE);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Время вышло — заявка уходит в очередь, карточка удаляется, счётчик пропусков растёт")
    void expiredHoldReturnsToQueue() {
        UUID id = UUID.randomUUID();
        Moderator moderator = moderator();
        ModerationAssignment active = assignment(moderator, id);
        active.setExpiresAt(Instant.now().minusSeconds(1));
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.EXPIRED);
        assertThat(moderator.getMissedInRow()).isEqualTo(1);
        assertThat(moderator.isPaused()).isFalse();
        verify(client, timeout(5000)).sendMessage(eq(CHAT), contains("вышло — она вернулась в очередь"), isNull(), isNull());
        verify(client).deleteMessage(CHAT, 42L);
    }

    @Test
    @DisplayName("Время вышло — запись статистики удаляется вместе с карточкой")
    void expiredHoldDeletesStatsMessage() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        active.setStatsMessageId(41L);
        active.setExpiresAt(Instant.now().minusSeconds(1));
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));

        queue.tick();

        verify(client, timeout(5000)).deleteMessage(CHAT, 41L);
        verify(client).deleteMessage(CHAT, 42L);
    }

    @Test
    @DisplayName("Третий пропуск подряд — менеджер становится неактивным")
    void thirdMissInRowPausesModerator() {
        UUID id = UUID.randomUUID();
        Moderator moderator = moderator();
        moderator.setMissedInRow(2);
        ModerationAssignment active = assignment(moderator, id);
        active.setExpiresAt(Instant.now().minusSeconds(1));
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));

        queue.tick();

        assertThat(moderator.getMissedInRow()).isEqualTo(3);
        assertThat(moderator.isPaused()).isTrue();
        verify(client, timeout(5000)).sendMessage(eq(CHAT), contains("Пропущено заявок подряд: 3"), isNull(), isNull());
    }

    @Test
    @DisplayName("pause-after-missed = 0 — менеджера не выключаем, сколько бы он ни пропустил")
    void zeroPauseThresholdNeverPauses() {
        properties.setPauseAfterMissed(0);
        UUID id = UUID.randomUUID();
        Moderator moderator = moderator();
        moderator.setMissedInRow(10);
        ModerationAssignment active = assignment(moderator, id);
        active.setExpiresAt(Instant.now().minusSeconds(1));
        onlyReview(active);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));

        queue.tick();

        assertThat(moderator.isPaused()).isFalse();
        assertThat(moderator.getMissedInRow()).isEqualTo(11);
    }

    @Test
    @DisplayName("Заявку уже закрыли или удалили — проверка её пропускает")
    void closedOrMissingAssignmentSkipped() {
        ModerationAssignment closed = assignment(moderator(), UUID.randomUUID());
        closed.setStatus(Status.DECIDED);
        ModerationAssignment gone = assignment(moderator(), UUID.randomUUID());
        gone.setId(12L);
        when(telegram.enabled()).thenReturn(true);
        when(assignments.findByStatus(Status.ACTIVE)).thenReturn(List.of(closed, gone));
        when(assignments.findById(11L)).thenReturn(Optional.of(closed));
        when(assignments.findById(12L)).thenReturn(Optional.empty());

        queue.tick();

        assertThat(closed.getStatus()).isEqualTo(Status.DECIDED);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Ошибка на одной заявке не мешает раздаче менеджерам")
    void reviewErrorDoesNotStopDispatch() {
        ModerationAssignment broken = assignment(moderator(), UUID.randomUUID());
        when(telegram.enabled()).thenReturn(true);
        when(assignments.findByStatus(Status.ACTIVE)).thenReturn(List.of(broken));
        when(assignments.findById(11L)).thenThrow(new IllegalStateException("база недоступна"));
        when(moderators.findByEnabledTrueOrderByUsername()).thenReturn(List.of());

        queue.tick();

        verify(moderators).findByEnabledTrueOrderByUsername();
    }

    @Test
    @DisplayName("Серия сигналов во время обхода вызывает один повтор сразу после него")
    void nestedTickRunsDispatchAgain() throws Exception {
        when(telegram.enabled()).thenReturn(true);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var passes = new AtomicInteger();
        when(assignments.findByStatus(Status.ACTIVE)).thenAnswer(inv -> {
            if (passes.incrementAndGet() == 1) {
                entered.countDown();
                resume.await();
            }
            return List.of();
        });

        queue.scheduled();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 50; i++) {
                queue.kick();
            }
            assertThat(passes.get()).isEqualTo(1);
        } finally {
            resume.countDown();
        }
        verify(moderators, timeout(5000).times(2)).findByEnabledTrueOrderByUsername();
        verify(assignments, times(2)).findByStatus(Status.ACTIVE);
    }

    // ───────── диспетчер: раздача ─────────

    @Test
    @DisplayName("Медленное удаление истёкшей карточки не задерживает раздачу")
    void expiryDoesNotBlockDispatch() throws Exception {
        UUID id = UUID.randomUUID();
        var old = assignment(moderator(), id);
        old.setExpiresAt(Instant.now().minusSeconds(1));
        onlyReview(old);
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));
        var deleting = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(inv -> {
            deleting.countDown();
            resume.await();
            return true;
        }).when(client).deleteMessage(CHAT, 42L);

        queue.kick();
        try {
            assertThat(deleting.await(5, TimeUnit.SECONDS)).isTrue();
            verify(moderators, timeout(5000)).findByEnabledTrueOrderByUsername();
            assertThat(old.getStatus()).isEqualTo(Status.EXPIRED);
        } finally {
            resume.countDown();
        }
        verify(client, timeout(5000)).sendMessage(eq(CHAT), contains("вышло"), isNull(), isNull());
    }

    @Test
    @DisplayName("Все отправители заняты: обход работает, идущая более 10 минут отправка не выдаётся снова")
    void dispatchDuringLongUploads() throws Exception {
        var active = waitingForDelivery();
        active.setAssignedAt(Instant.now().minus(Duration.ofMinutes(11)));
        onlyReview(active);
        when(applications.getById(active.getApplicationId()))
                .thenReturn(Optional.of(application(active.getApplicationId(), ApplicationStatus.PENDING)));
        var uploading = new CountDownLatch(3);
        var resume = new CountDownLatch(1);
        when(client.sendVideoById(anyLong(), anyString(), anyString(), any())).thenAnswer(inv -> {
            uploading.countDown();
            resume.await();
            return message("{\"message_id\":55}");
        });
        var first = claim("FILE");
        for (int i = 0; i < 3; i++) {
            queue.sendAsync(new ModerationQueue.Claim(11L + i, CHAT + i, first.offset(), first.card(),
                    first.platform(), first.videoUrl(), first.fileId(), null, null));
        }
        try {
            assertThat(uploading.await(5, TimeUnit.SECONDS)).isTrue();
            queue.kick();
            verify(moderators, timeout(5000)).findByEnabledTrueOrderByUsername();
            assertThat(active.getStatus()).isEqualTo(Status.ACTIVE);
            assertThat(active.getMessageId()).isNull();
        } finally {
            resume.countDown();
        }
        verify(assignments, timeout(5000).times(2)).findById(11L);
        verify(client).sendVideoById(eq(CHAT), eq("FILE"), anyString(), any());
    }

    @Test
    @DisplayName("Занятый, неактивный и вне часов менеджер заявку не получает")
    void busyOrUnavailableModeratorSkipped() {
        Moderator busy = moderator();
        Moderator paused = Moderator.builder().id(8L).username("paused_one").chatId(1L).utcOffset("+00:00")
                .workFrom(0).workTo(0).paused(true).build();
        Moderator noChat = Moderator.builder().id(9L).username("no_chat").utcOffset("+00:00").workFrom(0).workTo(0).build();
        when(telegram.enabled()).thenReturn(true);
        when(moderators.findByEnabledTrueOrderByUsername()).thenReturn(List.of(busy, paused, noChat));
        when(assignments.existsByModeratorIdAndStatus(7L, Status.ACTIVE)).thenReturn(true);

        queue.tick();

        verify(assignments, never()).lockNextApplication(anyLong(), any());
        verify(moderators, never()).findById(anyLong());
    }

    @Test
    @DisplayName("Гонка двух диспетчеров и сбой выдачи не роняют обход")
    void claimErrorsAreSwallowed() {
        Moderator first = moderator();
        Moderator second = Moderator.builder().id(8L).username("maria_check").telegramId(101L).chatId(101L)
                .utcOffset("+00:00").workFrom(0).workTo(0).build();
        when(telegram.enabled()).thenReturn(true);
        when(moderators.findByEnabledTrueOrderByUsername()).thenReturn(List.of(first, second));
        when(moderators.findById(7L)).thenThrow(new DataIntegrityViolationException("uq_active"));
        when(moderators.findById(8L)).thenThrow(new IllegalStateException("сбой"));

        queue.tick();

        verify(moderators).findById(7L);
        verify(moderators).findById(8L);
    }

    @Test
    @DisplayName("Свободный менеджер получает следующий ролик карточкой в Telegram")
    void freeModeratorReceivesNextApplication() {
        Moderator moderator = moderator();
        UUID id = UUID.randomUUID();
        when(telegram.enabled()).thenReturn(true);
        when(moderators.findByEnabledTrueOrderByUsername()).thenReturn(List.of(moderator));
        when(moderators.findById(7L)).thenReturn(Optional.of(moderator));
        when(assignments.lockNextApplication(eq(7L), any(Instant.class))).thenReturn(Optional.of(id));
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));
        ModerationAssignment[] saved = new ModerationAssignment[1];
        when(assignments.saveAndFlush(any())).thenAnswer(inv -> {
            saved[0] = inv.getArgument(0);
            saved[0].setId(11L);
            return saved[0];
        });
        when(assignments.findById(11L)).thenAnswer(inv -> Optional.ofNullable(saved[0]));
        when(client.sendMessage(eq(CHAT), anyString(), any(), isNull())).thenReturn(message("{\"message_id\":77}"));

        queue.tick();

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(client, timeout(5000)).sendMessage(eq(CHAT), text.capture(), eq(ModerationCard.decisionKeyboard(11L)), isNull());
        assertThat(text.getValue()).contains("A1B2C3D4", "Летняя кампания", "видео не удалось загрузить");
        verify(fetcher).fetchCurrentTikTok(eq("https://www.tiktok.com/@anya/video/1"), any());
    }

    @Test
    @DisplayName("Очередь отправки остановлена — сразу освобождаем заявку")
    void rejectedSendReleasesAssignment() {
        Moderator moderator = moderator();
        UUID id = UUID.randomUUID();
        when(telegram.enabled()).thenReturn(true);
        when(moderators.findByEnabledTrueOrderByUsername()).thenReturn(List.of(moderator));
        when(moderators.findById(7L)).thenReturn(Optional.of(moderator));
        when(assignments.lockNextApplication(eq(7L), any(Instant.class))).thenReturn(Optional.of(id));
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));
        when(assignments.saveAndFlush(any())).thenAnswer(inv -> {
            ModerationAssignment a = inv.getArgument(0);
            a.setId(11L);
            return a;
        });
        ModerationAssignment active = waitingForDelivery();
        queue.stop();

        queue.tick();
        queue.kick();

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        verify(assignments).saveAndFlush(any());
        verifyNoInteractions(client, fetcher);
    }

    // ───────── выдача заявки ─────────

    @Test
    @DisplayName("Выдача: срок — время на заявку плюс запас на отправку, file_id прошлой раздачи переиспользуется")
    void claimBuildsAssignment() {
        Moderator moderator = moderator();
        moderator.setUtcOffset("+03:00");
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-11-26T10:00:00Z");
        when(moderators.findById(7L)).thenReturn(Optional.of(moderator));
        when(assignments.lockNextApplication(eq(7L), any(Instant.class))).thenReturn(Optional.of(id));
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));
        when(assignments.findFirstByApplicationIdAndVideoFileIdNotNullOrderByIdDesc(id))
                .thenReturn(Optional.of(ModerationAssignment.builder().videoFileId("FILE-1").build()));
        when(assignments.saveAndFlush(any())).thenAnswer(inv -> {
            ModerationAssignment a = inv.getArgument(0);
            a.setId(31L);
            return a;
        });

        ModerationQueue.Claim claim = queue.claim(7L, now).orElseThrow();
        verify(assignments).lockNextApplication(7L, now.minus(Duration.ofMinutes(30)));

        ArgumentCaptor<ModerationAssignment> saved = ArgumentCaptor.forClass(ModerationAssignment.class);
        verify(assignments).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(Status.ACTIVE);
        assertThat(saved.getValue().getApplicationId()).isEqualTo(id);
        assertThat(saved.getValue().getApplicationPublicId()).isEqualTo("A1B2C3D4");
        assertThat(saved.getValue().getChatId()).isEqualTo(CHAT);
        assertThat(saved.getValue().getExpiresAt()).isEqualTo(now.plus(Duration.ofMinutes(30 + 10)));
        assertThat(claim.assignmentId()).isEqualTo(31L);
        assertThat(claim.fileId()).isEqualTo("FILE-1");
        assertThat(claim.offset()).isEqualTo(ZoneOffset.ofHours(3));
        assertThat(claim.platform()).isEqualTo(Platform.TIKTOK);
    }

    @Test
    @DisplayName("Выдача: менеджер пропал, стал недоступен или очередь пуста — ничего не выдаём")
    void claimReturnsEmptyWhenNothingToGive() {
        Instant now = Instant.now();
        assertThat(queue.claim(7L, now)).isEmpty();

        Moderator paused = moderator();
        paused.setPaused(true);
        when(moderators.findById(7L)).thenReturn(Optional.of(paused));
        assertThat(queue.claim(7L, now)).isEmpty();

        paused.setPaused(false);
        when(assignments.lockNextApplication(eq(7L), any(Instant.class))).thenReturn(Optional.empty());
        assertThat(queue.claim(7L, now)).isEmpty();
        verify(assignments, never()).saveAndFlush(any());
    }

    // ───────── отправка ─────────

    @Test
    @DisplayName("Отправка по file_id: видео без скачивания, срок отсчитывается от отправки")
    void sendByFileId() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        active.setMessageId(null);
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(client.sendVideoById(eq(CHAT), eq("FILE-1"), contains("Ролик на площадке"), any()))
                .thenReturn(message("{\"message_id\":55}"));

        queue.send(claim("FILE-1"));

        assertThat(active.getMessageId()).isEqualTo(55L);
        assertThat(active.getWithVideo()).isTrue();
        assertThat(active.getVideoFileId()).isEqualTo("FILE-1");
        assertThat(active.getExpiresAt()).isCloseTo(Instant.now().plus(Duration.ofMinutes(30)), within(1, java.time.temporal.ChronoUnit.MINUTES));
        verify(fetcher).prepareWindow(any());
        verifyNoMoreInteractions(fetcher);
    }

    private ModerationQueue.Claim claimWithStats(String statsFileId) {
        Application application = application(UUID.randomUUID(), ApplicationStatus.PENDING);
        application.setStatsRecordingKey("stats-recordings/s.mp4");
        return new ModerationQueue.Claim(11L, CHAT, ZoneOffset.UTC, ModerationCard.Data.of(application, 0, null),
                Platform.TIKTOK, "https://www.tiktok.com/@anya/video/1", "FILE-1",
                "https://storage.example/stats.mp4?sig=1", statsFileId);
    }

    private ModerationAssignment waitingForDelivery() {
        var active = assignment(moderator(), UUID.randomUUID());
        active.setMessageId(null);
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        return active;
    }

    @Test
    void slowTikTokMakesStatsActionableBeforeTheFileAndEditsOnlyThisCard() throws Exception {
        var a = waitingForDelivery();
        var old = claimWithStats("READY");
        var delayed = new ModerationQueue.Claim(11L, CHAT, old.offset(), old.card(), Platform.TIKTOK,
                old.videoUrl(), null, old.statsUrl(), "READY");
        Path clip = Path.of("slow.mp4");
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenAnswer(call -> {
            started.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("card blocked");
            return Optional.of(clip);
        });
        when(assignments.canLoadVideo(11L, CHAT, 55L)).thenReturn(true);
        when(client.sendReviewStats(eq(CHAT), eq(new RichVideo("READY", null)), contains("можно смотреть сразу"),
                eq(ModerationCard.decisionKeyboard(11L)))).thenReturn(new RichDelivery(55L, null, "READY"));
        var submenu = ModerationCard.revisionKeyboard(11L);
        when(client.updateReview(eq(CHAT), eq(55L), eq(new RichVideo(null, clip)), eq(new RichVideo("READY", null)),
                contains("1 — ролик"), eq(submenu))).thenReturn(new RichDelivery(55L, "CLIP", "READY"));
        Instant deadline;
        try (var worker = Executors.newSingleThreadExecutor()) {
            try {
                var delivered = worker.submit(() -> queue.send(delayed));
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                delivered.get(4, TimeUnit.SECONDS);
                assertThat(a.getMessageId()).isEqualTo(55L);
                assertThat(a.getStatsFileId()).isEqualTo("READY");
                assertThat(a.getVideoFileId()).isNull();
                deadline = a.getExpiresAt();
                queue.noteKeyboard(11L, CHAT, submenu);
                verify(fetcher).prepareWindow(any());
            } finally {
                release.countDown();
            }
        }
        verify(fetcher, timeout(5000)).cleanup(clip);
        assertThat(a.getMessageId()).isEqualTo(55L);
        assertThat(a.getVideoFileId()).isEqualTo("CLIP");
        assertThat(a.getStatsMessageId()).isEqualTo(55L);
        assertThat(a.getExpiresAt()).isEqualTo(deadline);
        verify(client).sendReviewStats(eq(CHAT), any(), anyString(), any());
        verify(client).updateReview(eq(CHAT), eq(55L), any(), any(), anyString(), eq(submenu));
        verifyNoMoreInteractions(client);
        verifyNoInteractions(applicationService);
    }

    @Test
    void inputDoesNotChangeTheAssignmentWhenTheActionLockIsLost() {
        var a = assignment(moderator(), UUID.randomUUID());
        a.setAwaitingRevision(true);
        a.setInputPromptId(51L);
        when(assignments.findById(11L)).thenReturn(Optional.of(a));
        when(sessions.lockForAction(11L, TG)).thenReturn(false);
        assertThat(queue.openRevision(11L, TG, 42L)).isFalse();
        assertThat(queue.beginRevision(11L, TG, 42L, 53L, "Страны")).isFalse();
        assertThat(queue.cancelRevision(11L, TG, 51L)).isFalse();
        assertThat(queue.beginRejection(11L, TG, 52L)).isFalse();
        assertThat(queue.beginReduction(11L, TG, 54L)).isFalse();
        assertThat(queue.cancelReduction(11L, TG, 55L)).isFalse();
        assertThat(queue.resetInput(11L, TG)).isFalse();
        assertThat(a.isAwaitingRevision()).isTrue();
        assertThat(a.getInputPromptId()).isEqualTo(51L);
        verify(assignments, never()).findById(anyLong());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DECIDED", "REVISION", "SKIPPED"})
    void completionDuringUploadPreservesTheOutcomeAndOnlyDeletesSkippedCards(String status) throws Exception {
        var a = waitingForDelivery();
        var state = Status.valueOf(status);
        var old = claimWithStats("READY");
        var claim = new ModerationQueue.Claim(11L, CHAT, old.offset(), old.card(), Platform.TIKTOK,
                old.videoUrl(), null, old.statsUrl(), "READY");
        var release = new CountDownLatch(1);
        Path clip = Path.of("in-flight.mp4");
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenAnswer(call -> {
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("card blocked");
            return Optional.of(clip);
        });
        when(assignments.canLoadVideo(11L, CHAT, 55L)).thenAnswer(call -> a.active());
        when(applications.getById(a.getApplicationId())).thenReturn(
                Optional.of(application(a.getApplicationId(), ApplicationStatus.APPROVED)));
        when(client.sendReviewStats(eq(CHAT), any(), anyString(), any()))
                .thenReturn(new RichDelivery(55L, null, "READY"));
        when(client.updateReview(eq(CHAT), eq(55L), any(), any(), anyString(), any())).thenAnswer(call -> {
            a.close(state, Instant.now());
            if (state == Status.DECIDED) a.setDecision(ApplicationStatus.APPROVED);
            if (state == Status.REVISION) a.setReason("Покажите <страны>");
            return new RichDelivery(55L, "CLIP", "READY");
        });
        when(client.editReview(eq(CHAT), eq(55L), eq("CLIP"), eq("READY"), anyString())).thenReturn(true);
        try {
            queue.send(claim);
            assertThat(a.getStatsFileId()).isEqualTo("READY");
        } finally {
            release.countDown();
        }
        verify(fetcher, timeout(5000)).cleanup(clip);
        assertThat(a.getStatus()).isEqualTo(state);
        assertThat(a.getVideoFileId()).isNull();
        if (state == Status.SKIPPED) {
            verify(client).deleteMessage(CHAT, 55L);
        } else {
            verify(client, never()).deleteMessage(anyLong(), anyLong());
            verify(client).editReview(eq(CHAT), eq(55L), eq("CLIP"), eq("READY"),
                    contains(state == Status.REVISION ? "Покажите &lt;страны&gt;" : "Принято"));
        }
        verifyNoInteractions(applicationService);
    }

    @Test
    void decisionBeforeSlowVideoIsReadyCannotReopenTheCard() throws Exception {
        var a = waitingForDelivery();
        Path clip = Path.of("closed.mp4");
        var release = new CountDownLatch(1);
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenAnswer(call -> {
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("card blocked");
            return Optional.of(clip);
        });
        when(client.sendMessage(eq(CHAT), contains("можно смотреть сразу"), any(), isNull()))
                .thenReturn(message("{\"message_id\":55}"));
        when(assignments.canLoadVideo(11L, CHAT, 55L)).thenAnswer(call -> a.active());
        try {
            queue.send(claim(null));
            assertThat(a.getMessageId()).isEqualTo(55L);
            a.close(Status.SKIPPED, Instant.now());
        } finally {
            release.countDown();
        }
        verify(fetcher, timeout(5000)).cleanup(clip);
        verify(client).sendMessage(eq(CHAT), anyString(), any(), isNull());
        verifyNoMoreInteractions(client);
        assertThat(a.getStatus()).isEqualTo(Status.SKIPPED);
    }

    @Test
    @DisplayName("Кандидата выбирает только фоновая задача после сохранения карточки, с повторной проверкой доступности")
    void prefetchChecksAvailabilityWhenWorkerRuns() {
        var active = waitingForDelivery();
        var job = new AtomicReference<Supplier<List<ModerationVideoFetcher.Candidate>>>();
        when(client.sendVideoById(eq(CHAT), eq("FILE"), anyString(), any()))
                .thenReturn(message("{\"message_id\":55}"));
        doAnswer(inv -> {
            assertThat(active.getMessageId()).isEqualTo(55L);
            job.set(inv.getArgument(0));
            return null;
        }).when(fetcher).prepareWindow(any());

        queue.send(claim("FILE"));

        verify(fetcher).prepareWindow(any());
        verifyNoMoreInteractions(fetcher);
        verifyNoInteractions(moderators);
        active.getModerator().setPaused(true);
        when(moderators.findByTelegramId(CHAT)).thenReturn(Optional.of(active.getModerator()));
        assertThat(job.get().get()).isEmpty();
        verify(assignments, never()).peekNextVideos(anyLong(), anyLong(), anyLong(), any(), any());
        verify(assignments, never()).lockNextApplication(anyLong(), any());
        verify(assignments, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("Ошибка постановки подготовки не отменяет доставленную карточку")
    void prefetchFailureCannotInvalidateSentCard() {
        var active = waitingForDelivery();
        when(client.sendVideoById(eq(CHAT), eq("FILE"), anyString(), any()))
                .thenReturn(message("{\"message_id\":55}"));
        doAnswer(inv -> { throw new IllegalStateException("Нет свободного слота"); })
                .when(fetcher).prepareWindow(any());

        queue.send(claim("FILE"));

        assertThat(active.getMessageId()).isEqualTo(55L);
        assertThat(active.getStatus()).isEqualTo(Status.ACTIVE);
        verify(fetcher).prepareWindow(any());
        verifyNoMoreInteractions(fetcher);
        verify(client, never()).deleteMessage(anyLong(), anyLong());
    }

    @Test
    @DisplayName("Адресный тест не инициирует подготовку настоящего ролика")
    void trialDoesNotPrepareRealVideo() {
        var active = waitingForDelivery();
        active.setApplicationId(null);
        active.setTrial(new ModerationTrial(null, "Без оффера", null, null,
                "https://www.tiktok.com/@test/video/1", Platform.TIKTOK, null, 1000L, 100L, 100L));
        when(client.sendVideoById(eq(CHAT), eq("FILE"), anyString(), any()))
                .thenReturn(message("{\"message_id\":55}"));

        queue.send(new ModerationQueue.Claim(11L, CHAT, ZoneOffset.UTC, ModerationCard.Data.trial(active, null),
                active.getTrial().platform(), active.getTrial().videoUrl(), "FILE", null, null));

        assertThat(active.getMessageId()).isEqualTo(55L);
        verifyNoInteractions(fetcher);
    }

    @Test
    @DisplayName("Ролик, запись, текст и кнопки в одном сообщении, оба file_id сохранены")
    void mixedSourcesProduceOneCard() {
        var active = waitingForDelivery();
        Path stats = Path.of("stats.mp4");
        when(fetcher.download("https://storage.example/stats.mp4?sig=1", "A1B2C3D4-stats.mp4"))
                .thenReturn(Optional.of(stats));
        var video = new RichVideo("FILE-1", null);
        var recording = new RichVideo(null, stats);
        when(client.sendReview(eq(CHAT), eq(video), eq(recording), anyString(), any()))
                .thenReturn(new RichDelivery(55L, "FILE-1", "STATS-1"));

        queue.send(claimWithStats(null));

        ArgumentCaptor<String> caption = ArgumentCaptor.forClass(String.class);
        verify(client).sendReview(eq(CHAT), eq(video), eq(recording), caption.capture(),
                eq(ModerationCard.decisionKeyboard(11L)));
        assertThat(caption.getValue()).contains("1 — ролик · 2 — запись экрана", "Сверьте аккаунт", "Ответьте до")
                .doesNotContain("выше", "storage.example");
        verifyNoMoreInteractions(client);
        assertThat(active.getMessageId()).isEqualTo(55L);
        assertThat(active.getStatsMessageId()).isEqualTo(55L);
        assertThat(active.getVideoFileId()).isEqualTo("FILE-1");
        assertThat(active.getStatsFileId()).isEqualTo("STATS-1");
        verify(fetcher).cleanup(stats);
    }

    @Test
    @DisplayName("При повторной выдаче не скачиваем файлы, по истечении времени карточку удаляем один раз")
    void cachedPairExpiresTogether() {
        var active = waitingForDelivery();
        when(client.sendReview(eq(CHAT), eq(new RichVideo("FILE-1", null)), eq(new RichVideo("STATS-1", null)),
                anyString(), any())).thenReturn(new RichDelivery(55L, "FILE-1", "STATS-1"));

        queue.send(claimWithStats("STATS-1"));
        assertThat(active.getStatsFileId()).isEqualTo("STATS-1");
        onlyReview(active);
        active.setExpiresAt(Instant.now().minusSeconds(1));
        when(applications.getById(active.getApplicationId()))
                .thenReturn(Optional.of(application(active.getApplicationId(), ApplicationStatus.PENDING)));

        queue.tick();

        assertThat(active.getStatus()).isEqualTo(Status.EXPIRED);
        verify(client, timeout(5000)).deleteMessage(CHAT, 55L);
        verify(fetcher).prepareWindow(any());
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    @DisplayName("При устаревшем кэше обновляем файлы и повторяем отправку пары")
    void pairReplacesStaleIds() {
        var active = waitingForDelivery();
        Path video = Path.of("video.mp4");
        Path stats = Path.of("stats.mp4");
        when(fetcher.fetch(any(), anyString())).thenReturn(Optional.of(video));
        when(fetcher.download(anyString(), anyString())).thenReturn(Optional.of(stats));
        when(client.sendReview(eq(CHAT), any(), any(), anyString(), any()))
                .thenThrow(new TelegramException(400, "wrong file identifier"))
                .thenReturn(new RichDelivery(55L, "FILE-2", "STATS-2"));

        queue.send(claimWithStats("STATS-1"));

        verify(client).sendReview(eq(CHAT), eq(new RichVideo(null, video)), eq(new RichVideo(null, stats)), anyString(), any());
        verify(fetcher).cleanup(video);
        verify(fetcher).cleanup(stats);
        assertThat(active.getVideoFileId()).isEqualTo("FILE-2");
        assertThat(active.getStatsFileId()).isEqualTo("STATS-2");
    }

    @Test
    void refreshKeepsCachedVideoWhenOnlyTheRecordingCanBeDownloaded() {
        var active = waitingForDelivery();
        Path stats = Path.of("stats.mp4");
        when(fetcher.download(anyString(), anyString())).thenReturn(Optional.of(stats));
        when(client.sendReview(eq(CHAT), any(), any(), anyString(), any()))
                .thenThrow(new TelegramException(400, "wrong file identifier"))
                .thenReturn(new RichDelivery(55L, "FILE-1", "STATS-2"));

        queue.send(claimWithStats("STATS-1"));

        verify(client).sendReview(eq(CHAT), eq(new RichVideo("FILE-1", null)), eq(new RichVideo(null, stats)),
                anyString(), any());
        verify(client, times(2)).sendReview(eq(CHAT), any(), any(), anyString(), any());
        verifyNoMoreInteractions(client);
        verify(fetcher).cleanup(stats);
        assertThat(active.getVideoFileId()).isEqualTo("FILE-1");
        assertThat(active.getStatsFileId()).isEqualTo("STATS-2");
    }

    @Test
    @DisplayName("Если Bot API не поддерживает sendRichMessage, запись доступна по ссылке в подписи ролика")
    void unsupportedRichMessagesKeepRecordingLinkInVideoCaption() {
        var active = waitingForDelivery();
        when(client.sendReview(eq(CHAT), any(), any(), anyString(), any()))
                .thenThrow(new TelegramException(404, "Not Found"));
        when(client.sendVideoById(eq(CHAT), eq("FILE-1"), contains("https://storage.example/stats.mp4?sig=1"), any()))
                .thenReturn(message("{\"message_id\":55}"));

        queue.send(claimWithStats("STATS-1"));

        verify(client).sendReview(eq(CHAT), any(), any(), anyString(), any());
        verify(client).sendVideoById(eq(CHAT), eq("FILE-1"), contains("Открыть запись экрана"),
                eq(ModerationCard.decisionKeyboard(11L)));
        verifyNoMoreInteractions(client);
        assertThat(active.getMessageId()).isEqualTo(55L);
        assertThat(active.getStatsMessageId()).isNull();
        assertThat(active.getVideoFileId()).isEqualTo("FILE-1");
        verify(fetcher).prepareWindow(any());
        verifyNoMoreInteractions(fetcher);
    }

    @Test
    @DisplayName("При недоступной записи — только ролик со ссылкой на запись")
    void statsRecordingFallsBackToLink() {
        var active = waitingForDelivery();
        when(client.sendVideoById(eq(CHAT), eq("FILE-1"), contains("https://storage.example/stats.mp4?sig=1"), any()))
                .thenReturn(message("{\"message_id\":55}"));

        queue.send(claimWithStats(null));

        assertThat(active.getMessageId()).isEqualTo(55L);
        assertThat(active.getStatsMessageId()).isNull();
        assertThat(active.getStatsFileId()).isNull();
        verify(client).sendVideoById(eq(CHAT), eq("FILE-1"), contains("Открыть запись экрана"), any());
        verifyNoMoreInteractions(client);
    }

    @Test
    @DisplayName("При недоступном ролике — запись с кнопками и ссылкой на публикацию")
    void recordingOnlyUsesVideoCaptionOnClose() {
        var active = waitingForDelivery();
        var claim = claimWithStats("STATS-1");
        when(client.sendVideoById(eq(CHAT), eq("STATS-1"), contains("Открыть ролик"), any()))
                .thenReturn(message("{\"message_id\":55}"));

        queue.send(new ModerationQueue.Claim(11L, CHAT, ZoneOffset.UTC, claim.card(), claim.platform(),
                claim.videoUrl(), null, claim.statsUrl(), claim.statsFileId()));

        assertThat(active.getWithVideo()).isFalse();
        assertThat(active.getVideoFileId()).isNull();
        assertThat(active.getStatsFileId()).isEqualTo("STATS-1");
        verify(client).sendVideoById(eq(CHAT), eq("STATS-1"), contains("Вложение — запись экрана"),
                eq(ModerationCard.decisionKeyboard(11L)));
        verifyNoMoreInteractions(client);
        onlyReview(active);
        when(applications.getById(active.getApplicationId()))
                .thenReturn(Optional.of(application(active.getApplicationId(), ApplicationStatus.APPROVED)));
        when(client.editCaption(eq(CHAT), eq(55L), anyString(), isNull())).thenReturn(true);

        queue.tick();

        verify(client, timeout(5000)).editCaption(eq(CHAT), eq(55L), contains("Решено на сайте"), isNull());
    }

    @Test
    @DisplayName("Нет ни одного файла — оба материала по ссылкам в одной карточке")
    void bothLinksInOneMessage() {
        var active = waitingForDelivery();
        var claim = claimWithStats(null);
        when(client.sendMessage(eq(CHAT), contains(claim.statsUrl()), any(), isNull()))
                .thenReturn(message("{\"message_id\":55}"));

        queue.send(new ModerationQueue.Claim(11L, CHAT, ZoneOffset.UTC, claim.card(), claim.platform(),
                claim.videoUrl(), null, claim.statsUrl(), null));

        verify(client).sendMessage(eq(CHAT), contains(claim.videoUrl()), eq(ModerationCard.decisionKeyboard(11L)), isNull());
        verifyNoMoreInteractions(client);
        assertThat(active.getMessageId()).isEqualTo(55L);
        assertThat(active.getWithVideo()).isFalse();
        assertThat(active.getStatsMessageId()).isNull();
    }

    @Test
    @DisplayName("Тайм-аут после отправки не вызывает отправку второй карточки")
    void uncertainFailureDoesNotDuplicateDelivery() {
        var active = waitingForDelivery();
        when(client.sendReview(eq(CHAT), any(), any(), anyString(), any()))
                .thenThrow(new TelegramException(0, "timeout"));

        queue.send(claimWithStats("STATS-1"));

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        verify(client).sendReview(eq(CHAT), any(), any(), anyString(), any());
        verifyNoMoreInteractions(client);
        assertThat(active.getModerator().isPaused()).isFalse();
    }

    @Test
    @DisplayName("При закрытии карточки с двумя файлами без file_id снимаем клавиатуру")
    void richDeliveryWithoutFileIdsStillDisablesButtons() {
        var active = waitingForDelivery();
        when(client.sendReview(eq(CHAT), any(), any(), anyString(), any()))
                .thenReturn(new RichDelivery(55L, null, null));
        queue.send(claimWithStats("STATS-1"));
        onlyReview(active);
        when(applications.getById(active.getApplicationId()))
                .thenReturn(Optional.of(application(active.getApplicationId(), ApplicationStatus.APPROVED)));

        queue.tick();

        verify(client, timeout(5000)).editMarkup(CHAT, 55L, null);
        verify(client, never()).editReview(anyLong(), anyLong(), any(), any(), anyString());
        verify(client, never()).editCaption(anyLong(), anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("Менеджер заблокировал бота — заявка не уходит, менеджер на паузе")
    void blockedBotOnPairPausesModerator() {
        var active = waitingForDelivery();
        when(client.sendReview(eq(CHAT), any(), any(), anyString(), any()))
                .thenThrow(new TelegramException(403, "bot was blocked by the user"));

        queue.send(claimWithStats("STATS-1"));

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        assertThat(active.getModerator().isPaused()).isTrue();
        verify(client).sendReview(eq(CHAT), any(), any(), anyString(), any());
        verifyNoMoreInteractions(client);
    }

    @Test
    @DisplayName("file_id не принят — ролик скачивается заново и уходит файлом, новый file_id запоминается")
    void staleFileIdDownloadsAgain() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        Path file = Path.of("/tmp/moderation-test/video.mp4");
        when(client.sendVideoById(anyLong(), anyString(), anyString(), any()))
                .thenThrow(new TelegramException(400, "wrong file identifier"));
        when(fetcher.fetch(Platform.TIKTOK, "https://www.tiktok.com/@anya/video/1")).thenReturn(Optional.of(file));
        when(client.sendVideo(eq(CHAT), eq(file), eq("A1B2C3D4.mp4"), anyString(), any(), isNull()))
                .thenReturn(message("{\"message_id\":56,\"video\":{\"file_id\":\"FILE-2\"}}"));

        queue.send(claim("FILE-1"));

        assertThat(active.getMessageId()).isEqualTo(56L);
        assertThat(active.getVideoFileId()).isEqualTo("FILE-2");
        assertThat(active.getWithVideo()).isTrue();
        verify(fetcher).cleanup(file);
    }

    @Test
    @DisplayName("Telegram сохранил ролик документом — берём file_id документа")
    void documentFileIdStored() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        Path file = Path.of("/tmp/moderation-test/video.mp4");
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenReturn(Optional.of(file));
        when(client.sendVideo(anyLong(), any(), anyString(), anyString(), any(), isNull()))
                .thenReturn(message("{\"message_id\":57,\"document\":{\"file_id\":\"DOC-1\"}}"));

        queue.send(claim(null));

        assertThat(active.getVideoFileId()).isEqualTo("DOC-1");
    }

    @Test
    @DisplayName("Telegram не принял видео — менеджер получает ссылку текстом, временный файл удаляется")
    void videoRejectedFallsBackToLink() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        Path file = Path.of("/tmp/moderation-test/video.mp4");
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenReturn(Optional.of(file));
        when(client.sendVideo(anyLong(), any(), anyString(), anyString(), any(), isNull()))
                .thenThrow(new TelegramException(413, "Request Entity Too Large"));
        when(client.sendMessage(eq(CHAT), contains("▶️ Открыть ролик"), any(), isNull()))
                .thenReturn(message("{\"message_id\":58}"));

        queue.send(claim(null));

        assertThat(active.getMessageId()).isEqualTo(58L);
        assertThat(active.getWithVideo()).isFalse();
        assertThat(active.getVideoFileId()).isNull();
        verify(fetcher).cleanup(file);
    }

    @Test
    @DisplayName("Менеджер заблокировал бота (403 на file_id) — заявка FAILED, менеджер на паузе")
    void blockedBotOnFileIdPausesModerator() {
        Moderator moderator = moderator();
        ModerationAssignment active = assignment(moderator, UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(client.sendVideoById(anyLong(), anyString(), anyString(), any()))
                .thenThrow(new TelegramException(403, "bot was blocked by the user"));

        queue.send(claim("FILE-1"));

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        assertThat(moderator.isPaused()).isTrue();
        verifyNoInteractions(fetcher);
    }

    @Test
    @DisplayName("Менеджер заблокировал бота (403 при загрузке видео) — заявка FAILED, менеджер на паузе")
    void blockedBotOnUploadPausesModerator() {
        Moderator moderator = moderator();
        ModerationAssignment active = assignment(moderator, UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        Path file = Path.of("/tmp/moderation-test/video.mp4");
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenReturn(Optional.of(file));
        when(client.sendVideo(anyLong(), any(), anyString(), anyString(), any(), isNull()))
                .thenThrow(new TelegramException(403, "Forbidden"));

        queue.send(claim(null));

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        assertThat(moderator.isPaused()).isTrue();
        verify(fetcher).cleanup(file);
        verify(client, never()).sendMessage(anyLong(), anyString(), any(), any());
    }

    @Test
    @DisplayName("Другая ошибка Telegram — заявка FAILED, но менеджер остаётся активным")
    void otherTelegramErrorFailsWithoutPause() {
        Moderator moderator = moderator();
        ModerationAssignment active = assignment(moderator, UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(client.sendMessage(anyLong(), anyString(), any(), isNull()))
                .thenThrow(new TelegramException(400, "chat not found"));

        queue.send(claim(null));

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        assertThat(moderator.isPaused()).isFalse();
    }

    @Test
    @DisplayName("Ошибка Telegram по уже закрытой заявке — статус не трогаем")
    void telegramErrorOnClosedAssignmentKeepsStatus() {
        ModerationAssignment decided = assignment(moderator(), UUID.randomUUID());
        decided.setStatus(Status.DECIDED);
        when(assignments.findById(11L)).thenReturn(Optional.of(decided));
        when(client.sendMessage(anyLong(), anyString(), any(), isNull()))
                .thenThrow(new TelegramException(500, "Internal"));

        queue.send(claim(null));

        assertThat(decided.getStatus()).isEqualTo(Status.DECIDED);
    }

    @Test
    @DisplayName("Неожиданная ошибка при отправке — заявка FAILED и вернётся в очередь")
    void unexpectedErrorFailsAssignment() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenThrow(new IllegalStateException("диск полон"));

        queue.send(claim(null));

        assertThat(active.getStatus()).isEqualTo(Status.FAILED);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Пока качали видео, ролик решили — отправленная карточка удаляется")
    void cardDeletedWhenAssignmentClosedDuringSend() {
        ModerationAssignment cancelled = assignment(moderator(), UUID.randomUUID());
        cancelled.setStatus(Status.CANCELLED);
        cancelled.setMessageId(null);
        when(assignments.findById(11L)).thenReturn(Optional.of(cancelled));
        when(client.sendMessage(anyLong(), anyString(), any(), isNull())).thenReturn(message("{\"message_id\":59}"));

        queue.send(claim(null));

        assertThat(cancelled.getMessageId()).isNull();
        verify(client).deleteMessage(CHAT, 59L);
        verify(fetcher, never()).prepareWindow(any());
    }

    @Test
    @DisplayName("Заявку удалили, пока шла отправка — карточка удаляется")
    void cardDeletedWhenAssignmentGone() {
        when(assignments.findById(11L)).thenReturn(Optional.empty());
        when(client.sendMessage(anyLong(), anyString(), any(), isNull())).thenReturn(message("{\"message_id\":60}"));

        queue.send(claim(null));

        verify(client).deleteMessage(CHAT, 60L);
        verify(fetcher, never()).prepareWindow(any());
    }

    // ───────── решения менеджера ─────────

    @Test
    void realApplicationWithdrawnDuringDownloadIsNeverSentToTelegram() {
        var file = Path.of("withdrawn.mp4");
        when(assignments.deliveryCancelled(11L, CHAT)).thenReturn(false, true);
        when(fetcher.fetchCurrentTikTok(anyString(), any())).thenReturn(Optional.of(file));

        queue.send(claim(null));

        verify(fetcher).cleanup(file);
        verifyNoInteractions(client);
    }

    @Test
    void cancellationDuringDownloadSkipsTelegramAndCleansUp() {
        ModerationAssignment active = assignment(moderator(), null);
        active.setTrial(new ModerationTrial(null, "Без оффера", null, null,
                "https://youtu.be/abcd1234", Platform.YOUTUBE_SHORTS, null, 1000L, 100L, 100L));
        when(assignments.deliveryCancelled(11L, CHAT)).thenAnswer(ignore -> !active.active());
        var file = Path.of("cancelled.mp4");
        when(fetcher.fetch(any(), anyString())).thenAnswer(ignore -> {
            active.close(Status.CANCELLED, Instant.now());
            return Optional.of(file);
        });
        queue.send(new ModerationQueue.Claim(11L, CHAT, ZoneOffset.UTC, ModerationCard.Data.trial(active, null),
                active.getTrial().platform(), active.getTrial().videoUrl(), null, null, null));

        verify(fetcher).cleanup(file);
        verifyNoInteractions(client, applicationService);
        assertThat(active.getStatus()).isEqualTo(Status.CANCELLED);
    }

    @Test
    void skipClearsTheCurrentDraftAndDoesNotCountAsAnExpiryOrDecision() {
        var active = assignment(moderator(), UUID.randomUUID());
        active.getModerator().setMissedInRow(2);
        active.setInputPromptId(51L);
        active.setReductionReplyId(52L);
        active.setPayoutReductionPercent(20);
        active.setReason("Нет звука");
        active.setStatsMessageId(41L);
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(applications.getByIdForUpdate(active.getApplicationId()))
                .thenReturn(Optional.of(application(active.getApplicationId(), ApplicationStatus.PENDING)));
        when(telegram.enabled()).thenReturn(true);

        assertThat(queue.skip(11, TG + 1, 42, null).done()).isFalse();
        assertThat(queue.skip(11, TG, 40, null).done()).isFalse();
        assertThat(queue.skip(11, TG, 54, 50L).done()).isFalse();
        assertThat(active.getStatus()).isEqualTo(Status.ACTIVE);
        assertThat(active.getReductionReplyId()).isEqualTo(52);
        assertThat(queue.skip(11, TG, 54, 52L).done()).isTrue();
        assertThat(active.getStatus()).isEqualTo(Status.SKIPPED);
        assertThat(active.getDecision()).isNull();
        assertThat(active.getInputPromptId()).isNull();
        assertThat(active.getReductionReplyId()).isNull();
        assertThat(active.getPayoutReductionPercent()).isNull();
        assertThat(active.getReason()).isNull();
        assertThat(active.getModerator().getMissedInRow()).isEqualTo(2);
        assertThat(active.getModerator().isPaused()).isFalse();
        assertThat(queue.confirmReduction(11, TG, 52).done()).isFalse();
        assertThat(queue.skip(11, TG, 42, null).done()).isFalse();
        verify(client, timeout(5000)).deleteMessage(CHAT, 51);
        verify(client).deleteMessage(CHAT, 41);
        verify(client).deleteMessage(CHAT, 42);
        verifyNoInteractions(applicationService);
        verify(assignments, timeout(2000)).findByStatus(Status.ACTIVE);
    }

    @Test
    void skipCannotOverrideASiteDecisionOrAnExpiredAssignment() {
        var active = assignment(moderator(), UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(applications.getByIdForUpdate(active.getApplicationId()))
                .thenReturn(Optional.of(application(active.getApplicationId(), ApplicationStatus.APPROVED)));
        assertThat(queue.skip(11, TG, 42, null).done()).isFalse();
        active.setExpiresAt(Instant.now().minusSeconds(1));
        assertThat(queue.skip(11, TG, 42, null).done()).isFalse();
        assertThat(active.getStatus()).isEqualTo(Status.ACTIVE);
        verifyNoInteractions(applicationService, client);
    }

    @Test
    void expiredDraftCannotBeAppliedBeforeDispatcherRuns() {
        var active = assignment(moderator(), UUID.randomUUID());
        active.setReductionReplyId(52L);
        active.setPayoutReductionPercent(20);
        active.setReason("Нет звука");
        active.setExpiresAt(Instant.now().minusSeconds(1));
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        assertThat(queue.confirmReduction(11, TG, 52).done()).isFalse();
        assertThat(queue.ownsActive(11, TG)).isFalse();
        verifyNoInteractions(applicationService);
    }

    @Test
    @DisplayName("Принять: решение уходит в отклик, заявка закрыта, пропуски обнулены, карточка с вердиктом")
    void approveDecidesApplication() {
        UUID id = UUID.randomUUID();
        Moderator moderator = moderator();
        moderator.setMissedInRow(2);
        ModerationAssignment active = assignment(moderator, id);
        active.setWithVideo(false);
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.APPROVED)));

        ModerationQueue.Outcome outcome = queue.decide(11L, TG, ApplicationStatus.APPROVED, "лишнее");

        assertThat(outcome).isEqualTo(new ModerationQueue.Outcome(true, "Принято"));
        verify(applicationService).moderateByManager(id,
                new ApplicationStatusUpdateRequestDTO(ApplicationStatus.APPROVED, "лишнее"), moderator);
        assertThat(active.getStatus()).isEqualTo(Status.DECIDED);
        assertThat(active.getDecision()).isEqualTo(ApplicationStatus.APPROVED);
        assertThat(active.getReason()).isNull();
        assertThat(moderator.getMissedInRow()).isZero();
        assertThat(moderator.getLastSeenAt()).isNotNull();
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(client, timeout(5000)).tryEditMessage(eq(CHAT), eq(42L), text.capture());
        assertThat(text.getValue()).endsWith("✅ <b>Принято</b>");
    }

    @ParameterizedTest
    @ValueSource(strings = {"approve", "reject", "reply", "reduce", "skip"})
    @DisplayName("Следующий ролик и ответ на нажатие не ждут правки или удаления предыдущего сообщения")
    void nextVideoDoesNotWaitForOldCard(String action) throws Exception {
        Moderator moderator = moderator();
        UUID id = UUID.randomUUID();
        UUID next = UUID.randomUUID();
        var old = assignment(moderator, id);
        if ("reply".equals(action)) {
            old.setInputPromptId(51L);
            old.setAwaitingReason(true);
        } else if ("reduce".equals(action)) {
            old.setReductionReplyId(52L);
            old.setPayoutReductionPercent(20);
            old.setReason("Нет звука");
        }
        var status = "reject".equals(action) || "reply".equals(action)
                ? ApplicationStatus.REJECTED : ApplicationStatus.APPROVED;
        when(telegram.enabled()).thenReturn(true);
        when(assignments.findById(11L)).thenReturn(Optional.of(old));
        when(applications.getById(id)).thenReturn(Optional.of(application(id, status)));
        when(applications.getByIdForUpdate(id)).thenReturn(Optional.of(application(id, ApplicationStatus.PENDING)));
        when(moderators.findByEnabledTrueOrderByUsername()).thenReturn(List.of(moderator));
        when(moderators.findById(7L)).thenReturn(Optional.of(moderator));
        when(assignments.lockNextApplication(eq(7L), any())).thenReturn(Optional.of(next));
        when(applications.getById(next)).thenReturn(Optional.of(application(next, ApplicationStatus.PENDING)));
        when(assignments.findFirstByApplicationIdAndVideoFileIdNotNullOrderByIdDesc(next))
                .thenReturn(Optional.of(ModerationAssignment.builder().videoFileId("NEXT").build()));
        var fresh = assignment(moderator, next);
        fresh.setId(12L);
        fresh.setMessageId(null);
        when(assignments.saveAndFlush(any())).thenAnswer(inv -> {
            ModerationAssignment saved = inv.getArgument(0);
            saved.setId(12L);
            return saved;
        });
        when(assignments.findById(12L)).thenReturn(Optional.of(fresh));
        when(client.sendVideoById(eq(CHAT), eq("NEXT"), anyString(), any()))
                .thenReturn(message("{\"message_id\":77}"));

        var editing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        if ("skip".equals(action)) {
            doAnswer(inv -> {
                editing.countDown();
                resume.await();
                return true;
            }).when(client).deleteMessage(CHAT, 42L);
        } else {
            when(client.editCaption(eq(CHAT), eq(42L), anyString(), isNull())).thenAnswer(inv -> {
                editing.countDown();
                resume.await();
                return true;
            });
        }

        try (var callback = Executors.newSingleThreadExecutor()) {
            var result = callback.submit(() -> switch (action) {
                case "reject" -> queue.decide(11L, TG, ApplicationStatus.REJECTED, "Нет звука");
                case "reply" -> queue.rejectReply(11L, TG, 51L, "Нет звука");
                case "reduce" -> queue.confirmReduction(11L, TG, 52L);
                case "skip" -> queue.skip(11L, TG, 42L, null);
                default -> queue.decide(11L, TG, ApplicationStatus.APPROVED, null);
            });
            try {
                assertThat(editing.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(result.get(5, TimeUnit.SECONDS).done()).isTrue();
                assertThat(old.getStatus()).isEqualTo("skip".equals(action) ? Status.SKIPPED : Status.DECIDED);
                verify(client, timeout(5000)).sendVideoById(eq(CHAT), eq("NEXT"), anyString(),
                        eq(ModerationCard.decisionKeyboard(12L)));
                verify(assignments).saveAndFlush(any());
            } finally {
                resume.countDown();
            }
        }
    }

    @Test
    @DisplayName("Отклонить: причина сохраняется и попадает в подпись под видео")
    void rejectKeepsReason() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        active.setAwaitingReason(true);
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.REJECTED)));
        when(client.editCaption(anyLong(), anyLong(), anyString(), any())).thenReturn(true);

        ModerationQueue.Outcome outcome = queue.decide(11L, TG, ApplicationStatus.REJECTED, "Нет интеграции");

        assertThat(outcome.done()).isTrue();
        assertThat(outcome.toast()).isEqualTo("Отклонено");
        assertThat(active.getReason()).isEqualTo("Нет интеграции");
        assertThat(active.isAwaitingReason()).isFalse();
        verify(client, timeout(5000)).editCaption(eq(CHAT), eq(42L), contains("❌ <b>Отклонено</b>: Нет интеграции"), isNull());
        verify(client, never()).editMarkup(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("Карточка ещё не отправлена — решение принимается без правки сообщения")
    void decideWithoutMessage() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        active.setMessageId(null);
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(applications.getById(id)).thenReturn(Optional.of(application(id, ApplicationStatus.APPROVED)));

        assertThat(queue.decide(11L, TG, ApplicationStatus.APPROVED, null).done()).isTrue();
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Чужую кнопку не нажать: заявка другого менеджера или закрытая — «Заявка уже закрыта»")
    void foreignOrClosedAssignmentRejected() {
        Moderator moderator = moderator();
        ModerationAssignment active = assignment(moderator, UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));

        assertThat(queue.decide(11L, 999L, ApplicationStatus.APPROVED, null))
                .isEqualTo(new ModerationQueue.Outcome(false, "Заявка уже закрыта"));
        moderator.setTelegramId(null);
        assertThat(queue.decide(11L, TG, ApplicationStatus.APPROVED, null).done()).isFalse();
        moderator.setTelegramId(TG);
        active.setStatus(Status.EXPIRED);
        assertThat(queue.decide(11L, TG, ApplicationStatus.APPROVED, null).done()).isFalse();
        assertThat(queue.decide(12L, TG, ApplicationStatus.APPROVED, null).done()).isFalse();
        verifyNoInteractions(applicationService, client);
    }

    @Test
    @DisplayName("Ролик решили на сайте между показом и нажатием — менеджер видит причину")
    void decidedElsewhereReturnsReason() {
        UUID id = UUID.randomUUID();
        ModerationAssignment active = assignment(moderator(), id);
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        doAnswer(inv -> {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Отклик уже не ждёт модерации: одобрен");
        }).when(applicationService).moderateByManager(eq(id), any(), any());

        ModerationQueue.Outcome outcome = queue.decide(11L, TG, ApplicationStatus.APPROVED, null);

        assertThat(outcome).isEqualTo(new ModerationQueue.Outcome(false, "Отклик уже не ждёт модерации: одобрен"));
        assertThat(active.getStatus()).isEqualTo(Status.ACTIVE);
    }

    @Test
    @DisplayName("Ошибка без текста — общая подсказка «Ролик уже не ждёт модерации»")
    void decidedElsewhereWithoutReason() {
        UUID id = UUID.randomUUID();
        when(assignments.findById(11L)).thenReturn(Optional.of(assignment(moderator(), id)));
        doAnswer(inv -> {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }).when(applicationService).moderateByManager(eq(id), any(), any());

        assertThat(queue.decide(11L, TG, ApplicationStatus.APPROVED, null).toast())
                .isEqualTo("Ролик уже не ждёт модерации");
    }

    @Test
    @DisplayName("«Своя причина»: флаг ожидания ставится только на своей активной заявке")
    void awaitReasonOnOwnAssignment() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));

        assertThat(queue.beginRejection(11L, TG, 51L)).isTrue();
        assertThat(active.isAwaitingReason()).isTrue();
        assertThat(queue.ownsActive(11L, TG)).isTrue();
        assertThat(queue.resetInput(11L, 999L)).isFalse();
        assertThat(active.isAwaitingReason()).isTrue();
        assertThat(queue.ownsActive(11L, 999L)).isFalse();
        assertThat(queue.resetInput(11L, TG)).isTrue();
        assertThat(active.isAwaitingReason()).isFalse();
    }

    @Test
    void cancelledReasonAndOutOfOrderReductionRepliesCannotChangeTheDecision() {
        var moderator = moderator();
        var active = assignment(moderator, UUID.randomUUID());
        when(assignments.findById(11L)).thenReturn(Optional.of(active));
        when(moderators.findByTelegramId(TG)).thenReturn(Optional.of(moderator));
        when(assignments.findFirstByModeratorIdAndStatus(7L, Status.ACTIVE)).thenReturn(Optional.of(active));
        when(applications.getById(active.getApplicationId()))
                .thenReturn(Optional.of(application(active.getApplicationId(), ApplicationStatus.PENDING)));

        assertThat(queue.beginRejection(11L, TG, 51L)).isTrue();
        assertThat(queue.previewReduction(TG, 51L, 52L, 20, "Текст")).isEmpty();
        assertThat(queue.resetInput(11L, TG)).isTrue();
        assertThat(queue.rejectReply(11L, TG, 51L, "Отменённая причина").done()).isFalse();
        assertThat(queue.beginReduction(11L, TG, 53L)).isTrue();
        assertThat(queue.previewReduction(TG, 53L, 55L, 20, "Новый ответ")).isPresent();
        assertThat(queue.previewReduction(TG, 53L, 54L, 10, "Старый ответ")).isEmpty();
        assertThat(active.getReason()).isEqualTo("Новый ответ");
        assertThat(queue.beginRejection(11L, TG, 51L)).isFalse();
        assertThat(queue.resetInput(11L, TG)).isTrue();
        assertThat(queue.confirmReduction(11L, TG, 55L).done()).isFalse();
        assertThat(active.active()).isTrue();
        verifyNoInteractions(applicationService);
    }

    @Test
    @DisplayName("Поиск заявки, для которой менеджер запросил свою причину отказа")
    void awaitingReasonFindsAssignment() {
        Moderator moderator = moderator();
        ModerationAssignment active = assignment(moderator, UUID.randomUUID());
        when(moderators.findByTelegramId(TG)).thenReturn(Optional.of(moderator));
        when(assignments.findFirstByModeratorIdAndStatus(7L, Status.ACTIVE)).thenReturn(Optional.of(active));

        assertThat(queue.awaitingReason(TG)).isEmpty();
        active.setAwaitingReason(true);
        assertThat(queue.awaitingReason(TG)).contains(11L);
        assertThat(queue.awaitingReason(999L)).isEmpty();
    }

    // ───────── менеджера убрали ─────────

    @Test
    @DisplayName("Менеджера убрали — его заявка снята, карточка удалена, ему пояснение")
    void releaseCancelsActiveAssignment() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        when(assignments.findFirstByModeratorIdAndStatus(7L, Status.ACTIVE)).thenReturn(Optional.of(active));

        queue.release(7L, "Вас убрали из списка");

        assertThat(active.getStatus()).isEqualTo(Status.CANCELLED);
        verify(client).deleteMessage(CHAT, 42L);
        verify(client).sendMessage(CHAT, "Вас убрали из списка", null, null);
    }

    @Test
    @DisplayName("Без текста, без отправленной карточки, без чата — Telegram лишний раз не трогаем")
    void releaseQuietCases() {
        ModerationAssignment unsent = assignment(moderator(), UUID.randomUUID());
        unsent.setMessageId(null);
        when(assignments.findFirstByModeratorIdAndStatus(7L, Status.ACTIVE)).thenReturn(Optional.of(unsent));
        queue.release(7L, null);
        assertThat(unsent.getStatus()).isEqualTo(Status.CANCELLED);
        verifyNoInteractions(client);

        ModerationAssignment noChat = assignment(moderator(), UUID.randomUUID());
        noChat.setChatId(null);
        when(assignments.findFirstByModeratorIdAndStatus(8L, Status.ACTIVE)).thenReturn(Optional.of(noChat));
        queue.release(8L, "текст");
        assertThat(noChat.getStatus()).isEqualTo(Status.CANCELLED);

        queue.release(9L, "текст");
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Менеджер заблокировал бота — пояснение не ушло, но заявка всё равно снята")
    void releaseSurvivesTelegramError() {
        ModerationAssignment active = assignment(moderator(), UUID.randomUUID());
        active.setMessageId(null);
        when(assignments.findFirstByModeratorIdAndStatus(7L, Status.ACTIVE)).thenReturn(Optional.of(active));
        when(client.sendMessage(anyLong(), anyString(), any(), any())).thenThrow(new TelegramException(403, "blocked"));

        queue.release(7L, "Вас убрали");

        assertThat(active.getStatus()).isEqualTo(Status.CANCELLED);
    }

    @Test
    @DisplayName("Outcome.fail — неуспех с текстом всплывашки")
    void outcomeFail() {
        assertThat(ModerationQueue.Outcome.fail("нет")).isEqualTo(new ModerationQueue.Outcome(false, "нет"));
    }
}
