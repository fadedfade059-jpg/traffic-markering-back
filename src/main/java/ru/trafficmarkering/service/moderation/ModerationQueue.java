package ru.trafficmarkering.service.moderation;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.dto.application.ApplicationStatusUpdateRequestDTO;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.moderation.ModerationAssignment;
import ru.trafficmarkering.model.moderation.ModerationTrial;
import ru.trafficmarkering.model.moderation.ModerationAssignment.Status;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.ModerationAssignmentRepository;
import ru.trafficmarkering.repository.ModeratorRepository;
import ru.trafficmarkering.service.application.ApplicationService;
import ru.trafficmarkering.service.application.ApplicationRevisionSubmitted;
import ru.trafficmarkering.service.notify.ApplicationNotifications.WorkSubmitted;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.util.PayoutCalculator;
import ru.trafficmarkering.service.moderation.ModerationDelivery.Sent;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Очередь модерации: «разгребание заявок». Каждый ролик на модерации (статус PENDING) отдаётся одному
 * свободному менеджеру в его рабочие часы; у менеджера одновременно одна заявка. Не ответил за
 * {@code moderation.hold-minutes} — сообщение удаляется, ролик уходит следующему. Решили ролик мимо бота
 * (на сайте) или удалили — заявка снимается.
 */
@Slf4j
@Service
public class ModerationQueue {

    /** Заявка взята, но так и не ушла в Telegram (например, сервер перезапустился) — освобождаем */
    private static final Duration UNSENT_TIMEOUT = Duration.ofMinutes(10);
    private static final int SEND_THREADS = 3;

    private final ModerationProperties properties;
    private final ModerationTelegram telegram;
    private final ModerationVideoFetcher fetcher;
    private final ModeratorRepository moderators;
    private final ModerationAssignmentRepository assignments;
    private final GetterApplication applications;
    private final ApplicationService applicationService;
    private final CampaignAccrualService accrual;
    private final FileStorage fileStorage;
    private final TransactionTemplate tx;
    private final ModerationSessions sessions;
    // В очереди только одинаковые сигналы полного обхода, без данных заявок. Если слот занят,
    // следующий обход уже запланирован. После взятия сигнала слот свободен для нового обхода.
    private final ThreadPoolExecutor dispatcher = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), Thread.ofPlatform().daemon().name("moderation-dispatch").factory(),
            new ThreadPoolExecutor.DiscardPolicy());
    private final ThreadPoolExecutor senders = new ThreadPoolExecutor(SEND_THREADS, SEND_THREADS, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200), Thread.ofPlatform().daemon().name("moderation-send-", 1).factory());
    private final ThreadPoolExecutor recordings = new ThreadPoolExecutor(SEND_THREADS, SEND_THREADS, 60, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("moderation-stats-", 1).factory());
    // Правка старых карточек не занимает отправителей. При перегрузке сохраняем синхронный путь.
    private final ThreadPoolExecutor edits = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200), Thread.ofPlatform().daemon().name("moderation-edit-", 1).factory(),
            new ThreadPoolExecutor.CallerRunsPolicy());
    // Ограничено числом отправителей. После рестарта оставшиеся без отправителя назначения
    // снова освобождаются по UNSENT_TIMEOUT, как и до изменения.
    private final Set<Long> sending = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, ModerationFastCard> updating = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor videos = new ThreadPoolExecutor(SEND_THREADS, SEND_THREADS, 60, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("moderation-video-", 1).factory());
    // В очереди остаются временные файлы. При перегрузке освобождаем файл, не занимая отправителя.
    private final ThreadPoolExecutor uploads = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(SEND_THREADS), Thread.ofPlatform().daemon().name("moderation-upload-", 1).factory());

    public ModerationQueue(ModerationProperties properties, ModerationTelegram telegram, ModerationVideoFetcher fetcher,
                           ModeratorRepository moderators, ModerationAssignmentRepository assignments,
                           GetterApplication applications, ApplicationService applicationService,
                           CampaignAccrualService accrual, FileStorage fileStorage, TransactionTemplate tx,
                           ModerationSessions sessions) {
        this.sessions = sessions;
        this.properties = properties;
        this.telegram = telegram;
        this.fetcher = fetcher;
        this.moderators = moderators;
        this.assignments = assignments;
        this.applications = applications;
        this.applicationService = applicationService;
        this.accrual = accrual;
        this.fileStorage = fileStorage;
        this.tx = tx;
    }

    @PreDestroy
    public void stop() {
        dispatcher.shutdownNow();
        senders.shutdownNow();
        videos.shutdownNow();
        uploads.shutdown(); // принятые задачи должны вернуть временные файлы
        recordings.shutdown();
        edits.shutdown();
    }

    private TelegramClient client() {
        return telegram.client();
    }

    Instant initialDeadline(Instant now) {
        return now.plus(hold()).plus(UNSENT_TIMEOUT);
    }

    private Duration hold() {
        return Duration.ofMinutes(Math.max(1, properties.getHoldMinutes()));
    }

    // ───────────────────────── диспетчер ─────────────────────────

    @Scheduled(fixedDelayString = "${moderation.dispatch-rate-ms:15000}", initialDelayString = "${moderation.initial-delay-ms:30000}")
    public void scheduled() {
        kick();
    }

    @TransactionalEventListener({ApplicationRevisionSubmitted.class, WorkSubmitted.class})
    public void onSubmitted() {
        kick();
    }

    /** Раздать сейчас, не дожидаясь расписания: менеджер решил заявку или вернулся с паузы */
    public void kick() {
        if (telegram.enabled()) {
            dispatcher.execute(this::tick);
        }
    }

    void tick() {
        if (!telegram.enabled()) {
            return;
        }
        try {
            dispatch();
        } catch (RuntimeException e) {
            log.error("Модерация: ошибка обхода очереди", e);
        }
    }

    private void dispatch() {
        Instant now = Instant.now();
        for (ModerationAssignment assignment : assignments.findByStatus(Status.ACTIVE)) {
            try {
                review(assignment.getId(), now);
            } catch (RuntimeException e) {
                log.error("Модерация: не удалось проверить заявку {}", assignment.getId(), e);
            }
        }
        for (Moderator moderator : moderators.findByEnabledTrueOrderByUsername()) {
            if (!moderator.available(now) || assignments.existsByModeratorIdAndStatus(moderator.getId(), Status.ACTIVE)) {
                continue;
            }
            try {
                var next = claim(moderator.getId(), now);
                if (next.isPresent()) {
                    sendAsync(next.get());
                } else if (sessions.markFinished(moderator.getId())) {
                    long chat = moderator.getChatId();
                    editAsync(() -> safeSend(chat, "✅ Проход завершён. Осталось 0.\n"
                            + "Откройте /session для нового прохода или возврата к обычной очереди."));
                }
            } catch (DataIntegrityViolationException e) {
                // параллельный диспетчер успел первым — следующий заход разберётся
                log.debug("Модерация: гонка при раздаче менеджеру {}", moderator.getUsername());
            } catch (RuntimeException e) {
                log.error("Модерация: не удалось выдать заявку менеджеру {}", moderator.getUsername(), e);
            }
        }
    }

    /** Что сделать с висящей заявкой после проверки в транзакции; Telegram трогаем уже вне её */
    private record Review(Status closedAs, Long chatId, Sent sent, Long separateStatsId,
                          String note, ModerationCard.Data card) {
    }

    private void review(Long assignmentId, Instant now) {
        Review review = tx.execute(status -> {
            ModerationAssignment assignment = assignments.findById(assignmentId).orElse(null);
            if (assignment == null || !assignment.active()) {
                return null;
            }
            Moderator moderator = assignment.getModerator();
            Optional<Application> application = assignment.getApplicationId() == null
                    ? Optional.empty() : applications.getById(assignment.getApplicationId());
            if (!assignment.isTrial() && application.filter(app -> matchesVersion(app, assignment)).isEmpty()) {
                assignment.close(Status.CANCELLED, now);
                String note = application.isEmpty() ? "🗑 Креатор отозвал ролик — заявка снята."
                        : "ℹ️ Ролик уже решили на сайте — заявка снята.";
                return new Review(Status.CANCELLED, assignment.getChatId(), Sent.from(assignment),
                        assignment.separateStatsMessageId(), note, application.map(this::card).orElse(null));
            }
            if (assignment.getMessageId() == null) {
                if (assignment.getAssignedAt().plus(UNSENT_TIMEOUT).isBefore(now) && !sending.contains(assignmentId)) {
                    assignment.close(Status.FAILED, now);
                }
                return null;
            }
            if (assignment.getExpiresAt().isAfter(now)) {
                return null;
            }
            assignment.close(Status.EXPIRED, now);
            if (assignment.isTrial()) {
                return new Review(Status.EXPIRED, assignment.getChatId(), Sent.from(assignment),
                        assignment.separateStatsMessageId(), "🧪 Время тестовой заявки вышло.", null);
            }
            moderator.setMissedInRow(moderator.getMissedInRow() + 1);
            boolean pause = properties.getPauseAfterMissed() > 0
                    && moderator.getMissedInRow() >= properties.getPauseAfterMissed();
            if (pause) {
                moderator.setPaused(true);
            }
            String note = pause
                    ? "⚪ Пропущено заявок подряд: " + moderator.getMissedInRow() + " — вы стали <b>неактивны</b>, "
                    + "заявки больше не приходят. Готовы снова — /on"
                    : "⏰ Время на заявку <code>" + TelegramClient.escape(assignment.getApplicationPublicId())
                    + "</code> вышло — она вернулась в очередь.";
            return new Review(Status.EXPIRED, assignment.getChatId(), Sent.from(assignment),
                    assignment.separateStatsMessageId(), note, null);
        });
        if (review == null || review.chatId() == null) {
            return;
        }
        editAsync(() -> finishReview(review));
    }

    private void editAsync(Runnable action) {
        edits.execute(() -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                log.warn("Модерация: не удалось обновить закрытую карточку ({})", e.getClass().getSimpleName());
            }
        });
    }

    private void finishReview(Review review) {
        if (review.closedAs() == Status.EXPIRED || review.card() == null) {
            deleteCard(review.chatId(), review.sent() == null ? null : review.sent().messageId(), review.separateStatsId());
            safeSend(review.chatId(), review.note());
        } else if (review.sent() != null) {
            closeCard(review.chatId(), review.sent(), review.card(), "ℹ️ Решено на сайте");
        }
    }

    /** Выданная заявка: всё для отправки, без JPA-сущностей */
    record Claim(long assignmentId, long chatId, ZoneOffset offset, ModerationCard.Data card,
                 Platform platform, String videoUrl, String fileId, String statsUrl, String statsFileId) {
    }

    Optional<Claim> claim(Long moderatorId, Instant now) {
        return tx.execute(status -> {
            sessions.lockModerator(moderatorId);
            Moderator moderator = moderators.findById(moderatorId).orElse(null);
            if (moderator == null || !moderator.available(now)) {
                return Optional.<Claim>empty();
            }
            Optional<UUID> next = assignments.lockNextApplication(moderatorId, now.minus(hold()));
            if (next.isEmpty()) {
                return Optional.<Claim>empty();
            }
            Application application = applications.getById(next.get()).orElseThrow();
            if (application.getStatus() != ApplicationStatus.PENDING || application.getRevisionRequestedAt() != null) {
                return Optional.empty();
            }
            String fileId = assignments.findFirstByApplicationIdAndVideoFileIdNotNullOrderByIdDesc(application.getId())
                    .map(ModerationAssignment::getVideoFileId).orElse(null);
            ModerationAssignment assignment = assignments.saveAndFlush(ModerationAssignment.builder()
                    .applicationId(application.getId())
                    .applicationPublicId(application.getPublicId())
                    .revisionCount(application.getRevisionCount())
                    .moderator(moderator)
                    .status(Status.ACTIVE)
                    .chatId(moderator.getChatId())
                    .assignedAt(now)
                    .expiresAt(initialDeadline(now))
                    .build());
            String statsKey = application.getStatsRecordingKey();
            String statsFileId = statsKey == null ? null
                    : assignments.findFirstByApplicationIdAndRevisionCountAndStatsFileIdNotNullOrderByIdDesc(
                            application.getId(), application.getRevisionCount())
                    .map(ModerationAssignment::getStatsFileId).orElse(null);
            return Optional.of(new Claim(assignment.getId(), moderator.getChatId(), moderator.offset(),
                    card(application, sessions.status(moderatorId).label()), application.getPlatform(), application.getVideoUrl(), fileId,
                    statsKey == null ? null : fileStorage.presignedUrl(statsKey), statsFileId));
        });
    }

    /** Тест адресный: обычная раздача не подхватит его и не отправит другому менеджеру. */
    Claim trialClaim(ModerationAssignment assignment) {
        ModerationTrial trial = assignment.getTrial();
        String key = trial.statsRecordingKey();
        return new Claim(assignment.getId(), assignment.getChatId(), assignment.getModerator().offset(),
                trialCard(assignment), trial.platform(), trial.videoUrl(), null,
                key == null ? null : fileStorage.presignedUrl(key), null);
    }

    private ModerationCard.Data trialCard(ModerationAssignment assignment) {
        var history = assignments.trialHistory(assignment.getTrialOwnerId(), assignment.getId());
        return ModerationCard.Data.trial(assignment, new ModerationCard.History(
                history.getApproved(), history.getRejected(), history.getReduced()));
    }

    private ModerationCard.Data card(Application application) {
        return card(application, "");
    }

    private ModerationCard.Data card(Application application, String progress) {
        long payout = application.getStatus() == ApplicationStatus.PENDING
                ? accrual.previewApproval(application) : application.accrued();
        var history = assignments.creatorHistory(application.getCreator().getId(), application.getId());
        return ModerationCard.Data.of(application, payout, history == null ? null : new ModerationCard.History(
                history.getApproved(), history.getRejected(), history.getReduced()), progress);
    }

    void sendAsync(Claim claim) {
        try {
            senders.execute(() -> send(claim));
        } catch (RejectedExecutionException e) {
            log.warn("Модерация: очередь отправки переполнена, заявка {} не отправлена", claim.assignmentId());
            markFailed(claim);
        }
    }

    private void markFailed(Claim claim) {
        tx.executeWithoutResult(status -> assignments.findById(claim.assignmentId())
                .filter(ModerationAssignment::active)
                .ifPresent(a -> a.close(Status.FAILED, Instant.now())));
    }

    void send(Claim claim) {
        if (!sending.add(claim.assignmentId())) {
            return;
        }
        ModerationFastCard fast = null;
        Sent saved = null;
        try {
            if (claim.platform() == Platform.TIKTOK && !claim.card().trial() && claim.fileId() == null
                    && claim.videoUrl() != null && !claim.videoUrl().isBlank()) {
                fast = new ModerationFastCard(claim, client(), fetcher, videos,
                        message -> assignments.canLoadVideo(claim.assignmentId(), claim.chatId(), message),
                        Duration.ofMillis(1200));
                updating.put(claim.assignmentId(), fast);
            }
            saved = deliver(claim, fast);
        } finally {
            sending.remove(claim.assignmentId());
            if (fast != null) {
                var active = fast;
                fast.finish(saved, uploads, updated -> saveVideo(claim, updated), updated -> reconcileEdit(claim, updated),
                        () -> updating.remove(claim.assignmentId(), active));
            }
        }
    }

    void noteKeyboard(long id, long chat, Object buttons) {
        var target = updating.get(id);
        if (target != null) {
            target.menu(chat, buttons);
        }
    }

    private boolean saveVideo(Claim claim, Sent updated) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!sessions.lockForAction(claim.assignmentId(), claim.chatId())
                    || !assignments.canLoadVideo(claim.assignmentId(), claim.chatId(), updated.messageId())) {
                return false;
            }
            return assignments.findById(claim.assignmentId()).map(a -> {
                if (!a.active() || !Objects.equals(a.getMessageId(), updated.messageId())) {
                    return false;
                }
                updated.store(a);
                return true;
            }).orElse(false);
        }));
    }

    /** Telegram принял правку, пока в БД уже завершали назначение. Восстанавливаем итог
     * по зафиксированному решению, не возвращая кнопки и не меняя решение в базе. */
    private void reconcileEdit(Claim claim, Sent updated) {
        long chat = claim.chatId();
        String text = tx.execute(status -> {
            var a = assignments.findById(claim.assignmentId()).orElse(null);
            if (a == null || !Objects.equals(a.getChatId(), chat) || !Objects.equals(a.getMessageId(), updated.messageId())
                    || !a.getModerator().isEnabled() || !a.getModerator().hasPrivateChat()
                    || !Objects.equals(a.getModerator().getChatId(), chat) || a.getApplicationId() == null) {
                return null;
            }
            if (a.getStatus() == Status.REVISION) {
                return revisionText(a.getApplicationPublicId(), a.getReason());
            }
            if (a.getStatus() != Status.DECIDED && a.getStatus() != Status.CANCELLED && !a.active()) {
                return null;
            }
            var app = applications.getById(a.getApplicationId()).orElse(null);
            if (app == null || app.getRevisionCount() != a.getRevisionCount()) {
                return null;
            }
            if (a.getStatus() == Status.DECIDED && a.getDecision() != null) {
                String verdict = ModerationCard.verdict(a.getDecision(), a.getReason(), a.getPayoutReductionPercent());
                return ModerationCard.closed(card(app), updated.media(), verdict);
            }
            return app.getStatus() == ApplicationStatus.PENDING ? null
                    : ModerationCard.closed(card(app), updated.media(), "ℹ️ Решено на сайте");
        });
        if (text == null) {
            client().deleteMessage(chat, updated.messageId());
        } else if (updated.media() == ModerationCard.Media.BOTH) {
            closeCardText(chat, updated, text);
        } else if (!closeSingleReview(chat, updated, text)) {
            client().editMarkup(chat, updated.messageId(), null);
        }
    }

    private Sent deliver(Claim claim, ModerationFastCard fast) {
        Sent sent;
        try {
            sent = new ModerationDelivery(client(), fetcher, claim, hold(),
                    () -> assignments.deliveryCancelled(claim.assignmentId(), claim.chatId()), recordings).send(fast);
            if (sent == null) {
                return null;
            }
        } catch (TelegramException e) {
            fail(claim, e);
            return null;
        } catch (RuntimeException e) {
            log.error("Модерация: ошибка выдачи ({})", e.getClass().getSimpleName());
            markFailed(claim);
            return null;
        }
        Boolean stillActive;
        try {
            stillActive = tx.execute(status -> assignments.findById(claim.assignmentId()).map(assignment -> {
                if (!assignment.active() || assignments.deliveryCancelled(claim.assignmentId(), claim.chatId())) {
                    return false;
                }
                sent.store(assignment);
                return true;
            }).orElse(false));
        } catch (OptimisticLockingFailureException e) {
            stillActive = false;
        }
        if (!Boolean.TRUE.equals(stillActive)) {
            // Пока шла отправка, ролик решили на сайте, тест отменили или менеджера убрали из списка.
            client().deleteMessage(claim.chatId(), sent.messageId());
            return null;
        } else if (!claim.card().trial()) {
            prepareNext(claim.assignmentId(), claim.chatId());
        }
        return sent;
    }

    /** Сохранение карточки уже завершено. В фоновую задачу не передаём саму карточку,
     * сведения о креаторе или ссылку на запись статистики. */
    private void prepareNext(long assignmentId, long chatId) {
        try {
            fetcher.prepareWindow(() -> nextCandidates(assignmentId, chatId));
        } catch (RuntimeException e) {
            log.debug("Модерация: подготовка следующего ролика недоступна ({})", e.getClass().getSimpleName());
        }
    }

    List<ModerationVideoFetcher.Candidate> nextCandidates(long assignmentId, long chatId) {
        Instant now = Instant.now();
        return moderators.findByTelegramId(chatId)
                .filter(moderator -> moderator.available(now))
                .stream()
                .flatMap(moderator -> assignments.peekNextVideos(assignmentId, moderator.getId(), chatId, now, now.minus(hold())).stream())
                .map(video -> new ModerationVideoFetcher.Candidate(video.getPublicId(), video.getVideoUrl()))
                .toList();
    }

    /** 403 — менеджер заблокировал бота: снимаем заявку и ставим его на паузу, ролик уйдёт другим */
    private void fail(Claim claim, TelegramException e) {
        log.warn("Модерация: карточка не доставлена, код Telegram {}", e.getCode());
        tx.executeWithoutResult(status -> assignments.findById(claim.assignmentId()).ifPresent(assignment -> {
            if (assignment.active()) {
                assignment.close(Status.FAILED, Instant.now());
            }
            if (!assignment.isTrial() && e.getCode() == 403) {
                assignment.getModerator().setPaused(true);
            }
        }));
    }

    // ───────────────────────── решения менеджера ─────────────────────────

    /** Итог нажатия: текст всплывашки в Telegram */
    public record Outcome(boolean done, String toast) {
        static Outcome fail(String toast) {
            return new Outcome(false, toast);
        }
    }

    private record Decided(long chatId, Sent sent, ModerationCard.Data card, String verdict) {
    }

    public record Reduction(long assignmentId, String publicId, long replyId, int percent, String reason,
                            long original, long reduced, boolean conditionalBonuses) {
    }

    public boolean beginReduction(long assignmentId, long telegramId, long promptId) {
        return beginInput(assignmentId, telegramId, promptId, false);
    }

    public boolean beginRejection(long assignmentId, long telegramId, long promptId) {
        return beginInput(assignmentId, telegramId, promptId, true);
    }

    private static boolean matchesVersion(Application app, ModerationAssignment a) {
        return app.getStatus() == ApplicationStatus.PENDING && app.getRevisionRequestedAt() == null
                && a.getRevisionCount() == app.getRevisionCount();
    }

    private ModerationAssignment revisable(long id, long telegramId) {
        var a = ownActive(id, telegramId);
        return a != null && !a.isTrial() && a.getMessageId() != null
                && Objects.equals(a.getChatId(), telegramId) && a.getModerator().hasPrivateChat() ? a : null;
    }

    boolean trial(long id, long telegramId) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            var a = ownActive(id, telegramId);
            return a != null && a.isTrial();
        }));
    }

    boolean openRevision(long id, long telegramId, long cardId) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!sessions.lockForAction(id, telegramId)) return false;
            var a = revisable(id, telegramId);
            if (a == null || a.getMessageId() != cardId) {
                return false;
            }
            a.resetInput();
            return true;
        }));
    }

    record RevisionCard(long assignmentId, long messageId) {}

    /** Команда работает и для уже доставленных карточек со старым набором кнопок. */
    Optional<RevisionCard> currentRevisionCard(long moderatorId, long chat) {
        return tx.execute(status -> {
            sessions.lockModerator(moderatorId);
            return assignments.findFirstByModeratorIdAndStatus(moderatorId, Status.ACTIVE)
                    .filter(a -> a.getMessageId() != null && !a.isTrial() && Objects.equals(a.getChatId(), chat))
                    .filter(a -> openRevision(a.getId(), chat, a.getMessageId()))
                    .map(a -> new RevisionCard(a.getId(), a.getMessageId()));
        });
    }

    // У текстового запроса нет готовой причины. Кнопка подтверждения подходит только к своему превью.
    boolean beginRevision(long id, long telegramId, long cardId, long promptId, String reason) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!sessions.lockForAction(id, telegramId)) return false;
            var a = revisable(id, telegramId);
            if (a == null || a.getMessageId() != cardId || promptId <= cardId
                    || (a.getInputPromptId() != null && a.getInputPromptId() >= promptId)) {
                return false;
            }
            a.resetInput();
            a.setAwaitingRevision(true);
            a.setInputPromptId(promptId);
            a.setReason(reason);
            return true;
        }));
    }

    boolean cancelRevision(long id, long telegramId, long promptId) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!sessions.lockForAction(id, telegramId)) return false;
            var a = revisable(id, telegramId);
            if (a == null || !a.isAwaitingRevision() || !Objects.equals(a.getInputPromptId(), promptId)) {
                return false;
            }
            a.resetInput();
            return true;
        }));
    }

    public Outcome requestRevision(long id, long telegramId, long promptId, String custom) {
        record Returned(Sent sent, String publicId, String reason) {}
        Returned result;
        try {
            result = tx.execute(status -> {
                if (!sessions.lockForAction(id, telegramId)) {
                    return null;
                }
                var a = revisable(id, telegramId);
                if (a == null || !a.isAwaitingRevision() || !Objects.equals(a.getInputPromptId(), promptId)
                        || (custom == null) == (a.getReason() == null)) {
                    return null;
                }
                String reason = custom == null ? a.getReason() : custom.strip();
                if (reason.isBlank() || reason.length() > 300) {
                    return null;
                }
                var moderator = a.getModerator();
                if (applications.getByIdForUpdate(a.getApplicationId()).filter(app -> matchesVersion(app, a)).isEmpty()
                        || !a.getExpiresAt().isAfter(Instant.now())) {
                    return null;
                }
                applicationService.requestRevision(a.getApplicationId(), reason);
                Instant now = Instant.now();
                a.close(Status.REVISION, now);
                a.setReason(reason);
                moderator.setMissedInRow(0);
                moderator.setLastSeenAt(now);
                return new Returned(Sent.from(a), a.getApplicationPublicId(), reason);
            });
        } catch (OptimisticLockingFailureException | ResponseStatusException e) {
            kick();
            return Outcome.fail("Заявка изменилась. Проверьте текущую карточку.");
        }
        if (result == null) {
            return Outcome.fail("Запрос устарел. Откройте текущую карточку.");
        }
        kick();
        if (telegram.enabled()) {
            editAsync(() -> closeCardText(telegramId, result.sent(), revisionText(result.publicId(), result.reason())));
        }
        return new Outcome(true, "Статистика отправлена на доработку");
    }

    private static String revisionText(String publicId, String reason) {
        return "🔄 <b>Статистика на доработке</b> · <code>" + TelegramClient.escape(publicId)
                + "</code>\n" + TelegramClient.escape(reason);
    }

    private boolean beginInput(long assignmentId, long telegramId, long promptId, boolean rejection) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            // Догрузка и ввод меняют одну версию назначения. Блокируем до первого чтения.
            if (!sessions.lockForAction(assignmentId, telegramId)) return false;
            ModerationAssignment assignment = ownActive(assignmentId, telegramId);
            if (assignment == null || promptId <= 0
                    || (assignment.getInputPromptId() != null && assignment.getInputPromptId() >= promptId)) {
                return false;
            }
            assignment.resetInput();
            assignment.setAwaitingReason(rejection);
            assignment.setInputPromptId(promptId);
            return true;
        }));
    }

    /** Ответ должен относиться к последнему запросу именно этой заявки. Пока это только черновик. */
    public Optional<Reduction> previewReduction(long telegramId, long promptId, long replyId,
                                                int percent, String reason) {
        if (promptId <= 0 || replyId <= 0 || percent < 1 || percent > 99
                || reason == null || reason.isBlank() || reason.length() > ModerationBot.REASON_MAX) {
            return Optional.empty();
        }
        return tx.execute(status -> moderators.findByTelegramId(telegramId)
                .filter(Moderator::isEnabled)
                .flatMap(m -> {
                    sessions.lockModerator(m.getId());
                    return assignments.findFirstByModeratorIdAndStatus(m.getId(), Status.ACTIVE);
                })
                .filter(a -> a.getExpiresAt().isAfter(Instant.now()) && !a.isAwaitingReason() && !a.isAwaitingRevision()
                        && Objects.equals(a.getInputPromptId(), promptId))
                .filter(a -> a.getReductionReplyId() == null || a.getReductionReplyId() < replyId)
                .flatMap(a -> {
                    if (a.isTrial()) {
                        return Optional.of(draft(a, replyId, percent, reason, a.getTrial().payoutKopecks(), false));
                    }
                    return Optional.ofNullable(a.getApplicationId()).flatMap(applications::getById)
                            .filter(app -> matchesVersion(app, a))
                            .map(app -> draft(a, replyId, percent, reason, accrual.previewApproval(app),
                                    app.submittedBySnapshot() && app.reservedRate() > app.creditableRate()));
                }));
    }

    private Reduction draft(ModerationAssignment assignment, long replyId, int percent, String reason,
                             long amount, boolean bonuses) {
        assignment.setReductionReplyId(replyId);
        assignment.setPayoutReductionPercent(percent);
        assignment.setReason(reason.strip());
        return new Reduction(assignment.getId(), assignment.getApplicationPublicId(), replyId, percent,
                assignment.getReason(), amount, PayoutCalculator.afterReduction(amount, percent), bonuses);
    }

    public boolean cancelReduction(long assignmentId, long telegramId, long replyId) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!sessions.lockForAction(assignmentId, telegramId)) return false;
            ModerationAssignment assignment = ownActive(assignmentId, telegramId);
            if (assignment == null || !Objects.equals(assignment.getReductionReplyId(), replyId)) {
                return false;
            }
            assignment.resetInput();
            return true;
        }));
    }

    /** Закрывает только назначение. Реальная заявка остаётся PENDING, адресный тест завершается. */
    public Outcome skip(long assignmentId, long telegramId, long messageId, Long reductionReplyId) {
        record Skipped(long card, Long separateStats, Long prompt, boolean trial, boolean inSession) {}
        Skipped skipped;
        try {
            skipped = tx.execute(status -> {
                if (!sessions.lockForAction(assignmentId, telegramId)) {
                    return null;
                }
                ModerationAssignment a = ownActive(assignmentId, telegramId);
                if (a == null || !Objects.equals(a.getChatId(), telegramId) || a.getMessageId() == null
                        || (reductionReplyId == null ? !Objects.equals(a.getMessageId(), messageId)
                            : !reductionReplyId.equals(a.getReductionReplyId()))) {
                    return null;
                }
                // Та же блокировка отклика, что при решении на сайте. Версия назначения
                // защищает от параллельного решения, отзыва теста и повторного нажатия.
                if (!a.isTrial()) {
                    if (applications.getByIdForUpdate(a.getApplicationId()).filter(app -> matchesVersion(app, a)).isEmpty()) {
                        return null;
                    }
                }
                Instant now = Instant.now();
                if (!a.getExpiresAt().isAfter(now)) {
                    return null;
                }
                Long prompt = a.getInputPromptId();
                boolean inSession = !a.isTrial() && sessions.status(a.getModerator().getId()).active();
                if (inSession) {
                    sessions.skip(a.getModerator().getId(), a.getApplicationId());
                }
                a.close(Status.SKIPPED, now);
                return new Skipped(a.getMessageId(), a.separateStatsMessageId(), prompt, a.isTrial(), inSession);
            });
        } catch (OptimisticLockingFailureException e) {
            return Outcome.fail("Заявка изменилась. Проверьте последнее сообщение");
        }
        if (skipped == null) {
            return Outcome.fail("Заявка закрыта или кнопка устарела");
        }
        kick();
        if (telegram.enabled()) {
            editAsync(() -> {
                deleteCard(telegramId, skipped.card(), skipped.separateStats());
                if (skipped.prompt() != null) {
                    client().deleteMessage(telegramId, skipped.prompt());
                }
            });
        }
        return new Outcome(true, skipped.trial()
                ? "Тестовая заявка пропущена" : skipped.inSession() ? "Ролик отложен до следующего прохода"
                : "Ролик возвращён в очередь без отказа");
    }

    public Outcome confirmReduction(long assignmentId, long telegramId, long replyId) {
        return decide(assignmentId, telegramId, ApplicationStatus.APPROVED, null, replyId);
    }

    public Outcome rejectReply(long assignmentId, long telegramId, long promptId, String reason) {
        if (promptId <= 0 || reason == null || reason.isBlank() || reason.length() > ModerationBot.REASON_MAX) {
            return Outcome.fail("Ответьте на запрос причины по текущей заявке");
        }
        return decide(assignmentId, telegramId, ApplicationStatus.REJECTED, reason, promptId);
    }

    /** Принять или отклонить. telegramId сверяется с менеджером заявки — чужую кнопку не нажать */
    public Outcome decide(long assignmentId, long telegramId, ApplicationStatus decision, String reason) {
        return decide(assignmentId, telegramId, decision, reason, null);
    }

    private Outcome decide(long assignmentId, long telegramId, ApplicationStatus decision, String reason, Long replyId) {
        Instant now = Instant.now();
        Decided decided;
        try {
            decided = tx.execute(status -> {
                if (!sessions.lockForAction(assignmentId, telegramId)) {
                    return null;
                }
                ModerationAssignment assignment = ownActive(assignmentId, telegramId);
                if (assignment == null) {
                    return null;
                }
                Moderator moderator = assignment.getModerator();
                Integer percent = null;
                String explanation = decision == ApplicationStatus.REJECTED ? reason : null;
                if (replyId != null && decision == ApplicationStatus.REJECTED) {
                    if (!assignment.isAwaitingReason() || !replyId.equals(assignment.getInputPromptId())) {
                        return null;
                    }
                } else if (replyId != null) {
                    if (!replyId.equals(assignment.getReductionReplyId()) || assignment.getPayoutReductionPercent() == null) {
                        return null;
                    }
                    percent = assignment.getPayoutReductionPercent();
                    explanation = assignment.getReason();
                }
                if (!assignment.isTrial()) {
                    if (assignments.outdatedRecording(assignment.getApplicationId(), assignment.getRevisionCount())) {
                        return null;
                    }
                    if (percent != null) {
                        applicationService.approveWithReduction(assignment.getApplicationId(), percent, explanation, moderator);
                    } else {
                        applicationService.moderateByManager(assignment.getApplicationId(),
                                new ApplicationStatusUpdateRequestDTO(decision, reason), moderator);
                    }
                    moderator.setMissedInRow(0);
                    moderator.setLastSeenAt(now);
                }
                assignment.close(Status.DECIDED, now);
                assignment.setDecision(decision);
                assignment.setReason(explanation);
                assignment.setPayoutReductionPercent(percent);
                ModerationCard.Data data = assignment.isTrial() ? trialCard(assignment)
                        : card(applications.getById(assignment.getApplicationId()).orElseThrow());
                return new Decided(assignment.getChatId(), Sent.from(assignment),
                        data, ModerationCard.verdict(decision, explanation, percent));
            });
        } catch (OptimisticLockingFailureException e) {
            kick();
            return Outcome.fail("Заявка изменилась. Проверьте последнее сообщение");
        } catch (ResponseStatusException e) {
            // ролик решили на сайте или отозвали между показом и нажатием
            kick();
            return Outcome.fail(e.getReason() != null ? e.getReason() : "Ролик уже не ждёт модерации");
        }
        if (decided == null) {
            return Outcome.fail(replyId == null ? "Заявка уже закрыта" : "Подтверждение устарело");
        }
        kick();
        if (decided.sent() != null) {
            editAsync(() -> closeCard(decided.chatId(), decided.sent(), decided.card(), decided.verdict()));
        }
        return new Outcome(true, decision == ApplicationStatus.REJECTED ? "Отклонено"
                : replyId != null ? "Принято со снижением" : "Принято");
    }

    /** При смене действия предыдущий ввод и кнопки подтверждения становятся недействительны. */
    public boolean resetInput(long assignmentId, long telegramId) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!sessions.lockForAction(assignmentId, telegramId)) return false;
            ModerationAssignment assignment = ownActive(assignmentId, telegramId);
            if (assignment == null) {
                return false;
            }
            assignment.resetInput();
            return true;
        }));
    }

    /** Заявка, к которой менеджер пишет причину отказа */
    public Optional<Long> awaitingReason(long telegramId) {
        return tx.execute(status -> moderators.findByTelegramId(telegramId)
                .filter(Moderator::isEnabled)
                .flatMap(moderator -> assignments.findFirstByModeratorIdAndStatus(moderator.getId(), Status.ACTIVE))
                .filter(a -> a.getExpiresAt().isAfter(Instant.now()) && a.isAwaitingReason())
                .map(ModerationAssignment::getId));
    }

    public boolean ownsActive(long assignmentId, long telegramId) {
        return Boolean.TRUE.equals(tx.execute(status -> ownActive(assignmentId, telegramId) != null));
    }

    private ModerationAssignment ownActive(long assignmentId, long telegramId) {
        return assignments.findById(assignmentId)
                .filter(ModerationAssignment::active)
                .filter(a -> (a.isTrial() || a.getApplicationId() != null) && a.getExpiresAt().isAfter(Instant.now()))
                .filter(a -> a.getModerator().isEnabled() && a.getModerator().getTelegramId() != null && a.getModerator().getTelegramId() == telegramId)
                .orElse(null);
    }

    /** Менеджера убрали из списка: его заявка возвращается в очередь */
    public void release(Long moderatorId, String note) {
        Optional<ModerationAssignment> released = tx.execute(status -> {
            sessions.finish(moderatorId);
            Optional<ModerationAssignment> active = assignments.findFirstByModeratorIdAndStatus(moderatorId, Status.ACTIVE);
            active.ifPresent(a -> a.close(Status.CANCELLED, Instant.now()));
            return active;
        });
        kick();
        released.ifPresent(assignment -> removeMessages(assignment, note));
    }

    void removeMessages(ModerationAssignment assignment, String note) {
        Long chatId = assignment.getChatId();
        if (chatId == null) {
            return;
        }
        deleteCard(chatId, assignment.getMessageId(), assignment.separateStatsMessageId());
        if (note != null) {
            safeSend(chatId, note);
        }
    }

    private void deleteCard(long chatId, Long messageId, Long separateStatsId) {
        if (messageId != null) {
            client().deleteMessage(chatId, messageId);
        }
        if (separateStatsId != null) {
            client().deleteMessage(chatId, separateStatsId);
        }
    }

    private void closeCard(long chatId, Sent sent, ModerationCard.Data card, String verdict) {
        closeCardText(chatId, sent, ModerationCard.closed(card, sent.media(), verdict));
    }

    private void closeCardText(long chatId, Sent sent, String text) {
        long messageId = sent.messageId();
        switch (sent.media()) {
            case BOTH -> {
                if (sent.videoId() == null || sent.recordingId() == null
                        || !client().editReview(chatId, messageId, sent.videoId(), sent.recordingId(), text)) {
                    client().editMarkup(chatId, messageId, null);
                }
            }
            case VIDEO, RECORDING -> {
                if (!client().editCaption(chatId, messageId, text, null) && !closeSingleReview(chatId, sent, text)) {
                    client().editMarkup(chatId, messageId, null);
                }
            }
            case LINKS -> {
                if (!client().tryEditMessage(chatId, messageId, text)) {
                    client().editMarkup(chatId, messageId, null);
                }
            }
        }
    }

    // У обычной карточки с одним видео подпись меняет editCaption, у ранней — rich_message.
    private boolean closeSingleReview(long chatId, Sent sent, String text) {
        if (sent.recordingId() == null && sent.videoId() == null) {
            return false;
        }
        try {
            client().updateReview(chatId, sent.messageId(),
                    sent.videoId() == null ? null : new TelegramClient.RichVideo(sent.videoId(), null),
                    sent.recordingId() == null ? null : new TelegramClient.RichVideo(sent.recordingId(), null),
                    text, null);
            return true;
        } catch (TelegramException failure) {
            return false;
        }
    }

    private void safeSend(long chatId, String html) {
        try {
            client().sendMessage(chatId, html, null, null);
        } catch (RuntimeException e) {
            log.debug("Модерация: сообщение в чат {} не ушло: {}", chatId, e.getMessage());
        }
    }
}
