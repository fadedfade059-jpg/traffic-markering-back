package ru.trafficmarkering.service.moderation;

import jakarta.annotation.PreDestroy;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.brand.BrandBilling;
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
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.util.PayoutCalculator;
import ru.trafficmarkering.service.moderation.ModerationDelivery.Sent;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Очередь модерации: «разгребание заявок». Каждый ролик на модерации (статус PENDING) отдаётся одному
 * свободному менеджеру в его рабочие часы; у менеджера одновременно одна заявка. Не ответил за
 * {@code moderation.hold-minutes} — сообщение удаляется, ролик уходит следующему. Решили ролик мимо бота
 * (на сайте) или удалили — заявка снимается.
 */
@Slf4j
@Service
public class ModerationQueue {
    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryGuard guard = DeliveryGuard.standard();


    /** Заявка взята, но так и не ушла в Telegram (например, сервер перезапустился) — освобождаем */
    private static final Duration UNSENT_TIMEOUT = Duration.ofMinutes(10);

    private final ModerationProperties properties;
    private final ModerationTelegram telegram;
    private final ModerationVideoFetcher fetcher;
    private final ModeratorRepository moderators;
    private final ModerationAssignmentRepository assignments;
    private final GetterApplication applications;
    private final ApplicationService applicationService;
    private final CampaignAccrualService accrual;
    private final BrandBilling brandBilling;
    private final FileStorage fileStorage;
    private final TransactionTemplate tx;
    private final AtomicBoolean ticking = new AtomicBoolean();
    /** Пока шёл обход, попросили раздать ещё раз (менеджер освободился) — обойдём сразу же */
    private final AtomicBoolean again = new AtomicBoolean();
    private final ThreadPoolExecutor senders = new ThreadPoolExecutor(3, 3, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200), r -> {
        Thread thread = new Thread(r, "moderation-send");
        thread.setDaemon(true);
        return thread;
    });

    public ModerationQueue(ModerationProperties properties, ModerationTelegram telegram, ModerationVideoFetcher fetcher,
                           ModeratorRepository moderators, ModerationAssignmentRepository assignments,
                           GetterApplication applications, ApplicationService applicationService,
                           CampaignAccrualService accrual, FileStorage fileStorage, TransactionTemplate tx,
                           BrandBilling brandBilling) {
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
        this.brandBilling = brandBilling;
    }

    @PreDestroy
    public void stop() {
        senders.shutdownNow();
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
        tick();
    }

    /** Раздать сейчас, не дожидаясь расписания: менеджер решил заявку или вернулся с паузы */
    public void kick() {
        try {
            senders.execute(this::tick);
        } catch (RejectedExecutionException e) {
            log.debug("Модерация: очередь отправки занята, раздача — по расписанию");
        }
    }

    void tick() {
        if (!telegram.enabled() || (guard.restricted() && guard.chats().isEmpty())) {
            return;
        }
        if (!ticking.compareAndSet(false, true)) {
            again.set(true);
            return;
        }
        try {
            do {
                again.set(false);
                dispatch();
            } while (again.get());
        } finally {
            ticking.set(false);
        }
    }

    private boolean eligible(Long chat) {
        return !guard.restricted() || (chat != null && guard.allowsChat(chat));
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
            if (!eligible(moderator.getChatId()) || !moderator.available(now)
                    || assignments.existsByModeratorIdAndStatus(moderator.getId(), Status.ACTIVE)) {
                continue;
            }
            try {
                claim(moderator.getId(), now).ifPresent(this::sendAsync);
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
            if (assignment == null || !assignment.active() || !eligible(assignment.getChatId())) {
                return null;
            }
            Moderator moderator = assignment.getModerator();
            Optional<Application> application = assignment.getApplicationId() == null
                    ? Optional.empty() : applications.getById(assignment.getApplicationId());
            if (!assignment.isTrial() && (application.isEmpty() || application.get().getStatus() != ApplicationStatus.PENDING)) {
                assignment.close(Status.CANCELLED, now);
                String note = application.isEmpty() ? "🗑 Креатор отозвал ролик — заявка снята."
                        : "ℹ️ Ролик уже решили на сайте — заявка снята.";
                return new Review(Status.CANCELLED, assignment.getChatId(), Sent.from(assignment),
                        assignment.separateStatsMessageId(), note, application.map(this::card).orElse(null));
            }
            if (assignment.getMessageId() == null) {
                // A test delivery without ACK may already be visible. Keep it active for manual review.
                if (!guard.restricted() && assignment.getAssignedAt().plus(UNSENT_TIMEOUT).isBefore(now)) {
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
        if (review.closedAs() == Status.EXPIRED || review.card() == null) {
            if (review.sent() != null) {
                client().deleteMessage(review.chatId(), review.sent().messageId());
            }
            if (review.separateStatsId() != null) {
                client().deleteMessage(review.chatId(), review.separateStatsId());
            }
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
            Moderator moderator = moderators.findById(moderatorId).orElse(null);
            if (moderator == null || !eligible(moderator.getChatId()) || !moderator.available(now)) {
                return Optional.<Claim>empty();
            }
            Optional<UUID> next = assignments.lockNextApplication(moderatorId, now.minus(hold()));
            if (next.isEmpty()) {
                return Optional.<Claim>empty();
            }
            Application application = applications.getById(next.get()).orElseThrow();
            String fileId = assignments.findFirstByApplicationIdAndVideoFileIdNotNullOrderByIdDesc(application.getId())
                    .map(ModerationAssignment::getVideoFileId).orElse(null);
            ModerationAssignment assignment = assignments.saveAndFlush(ModerationAssignment.builder()
                    .applicationId(application.getId())
                    .applicationPublicId(application.getPublicId())
                    .moderator(moderator)
                    .status(Status.ACTIVE)
                    .chatId(moderator.getChatId())
                    .assignedAt(now)
                    .expiresAt(initialDeadline(now))
                    .build());
            var card = card(application);
            String statsKey = card.statsRecordingKey();
            // The Telegram cache is keyed by application, not by evidence version.
            String statsFileId = statsKey == null || application.isBrandSubmission() ? null
                    : assignments.findFirstByApplicationIdAndStatsFileIdNotNullOrderByIdDesc(application.getId())
                    .map(ModerationAssignment::getStatsFileId).orElse(null);
            return Optional.of(new Claim(assignment.getId(), moderator.getChatId(), moderator.offset(),
                    card, application.getPlatform(), application.getVideoUrl(), fileId,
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
        long payout = application.getStatus() == ApplicationStatus.PENDING
                ? accrual.previewApproval(application) : application.accrued();
        var history = assignments.creatorHistory(application.getCreator().getId(), application.getId());
        var item = application.isBrandSubmission() && application.getStatus() == ApplicationStatus.PENDING
                ? brandBilling.moderationItem(application.getId()) : null;
        String original = item == null || item.originalKey() == null ? null : fileStorage.presignedUrl(item.originalKey());
        return ModerationCard.Data.of(application, payout, history == null ? null : new ModerationCard.History(
                history.getApproved(), history.getRejected(), history.getReduced()), original, item);
    }

    void sendAsync(Claim claim) {
        if (!eligible(claim.chatId())) return;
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

    private boolean staleProof(Claim claim) {
        var proof = claim.card().proof();
        if (proof == null || proof.proofVersion() == null) return false;
        var current = brandBilling.moderationItem(proof.applicationId());
        return current == null || current.legacyProofRequired() || !proof.proofVersion().equals(current.proofVersion())
                || !Objects.equals(claim.card().statsRecordingKey(), current.effectiveProofKey());
    }

    void send(Claim claim) {
        if (!eligible(claim.chatId())) return;
        Sent sent;
        try {
            // The evidence can be replaced while the recording is being downloaded.
            var changed = new AtomicBoolean();
            sent = new ModerationDelivery(client(), fetcher, claim, hold(), () -> {
                if (assignments.deliveryCancelled(claim.assignmentId(), claim.chatId())) return true;
                if (staleProof(claim)) changed.set(true);
                return changed.get();
            }).send();
            if (sent == null) {
                if (changed.get()) markFailed(claim);
                return;
            }
        } catch (TelegramException e) {
            if (guard.restricted() && e.getCode() <= 0) {
                log.warn("Модерация: отправка не подтверждена, требуется ручная проверка.");
                return;
            }
            fail(claim, e);
            return;
        } catch (RuntimeException e) {
            if (guard.restricted()) {
                log.warn("Модерация: результат отправки неизвестен, требуется ручная проверка.");
                return;
            }
            log.error("Модерация: заявка {} не отправлена", claim.assignmentId(), e);
            markFailed(claim);
            return;
        }
        Boolean stillActive;
        try {
            stillActive = tx.execute(status -> assignments.findById(claim.assignmentId()).map(assignment -> {
                if (!assignment.active() || assignments.deliveryCancelled(claim.assignmentId(), claim.chatId())) {
                    return false;
                }
                if (staleProof(claim)) {
                    assignment.close(Status.CANCELLED, Instant.now());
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
        }
    }

    /** 403 — менеджер заблокировал бота: снимаем заявку и ставим его на паузу, ролик уйдёт другим */
    private void fail(Claim claim, TelegramException e) {
        if (guard.restricted()) log.warn("Модерация: Telegram отклонил доставку (код {}).", e.getCode());
        else log.warn("Модерация: заявка {} не доставлена в чат {}: {}", claim.assignmentId(), claim.chatId(), e.getMessage());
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
    public record Outcome(boolean done, String toast, boolean refreshReduction) {
        public Outcome(boolean done, String toast) {
            this(done, toast, false);
        }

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

    private boolean beginInput(long assignmentId, long telegramId, long promptId, boolean rejection) {
        return Boolean.TRUE.equals(tx.execute(status -> {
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
                .flatMap(m -> assignments.findFirstByModeratorIdAndStatus(m.getId(), Status.ACTIVE))
                .filter(a -> a.getExpiresAt().isAfter(Instant.now()) && !a.isAwaitingReason()
                        && Objects.equals(a.getInputPromptId(), promptId))
                .filter(a -> a.getReductionReplyId() == null || a.getReductionReplyId() < replyId)
                .flatMap(a -> {
                    if (a.isTrial()) {
                        return Optional.of(draft(a, replyId, percent, reason,
                                new CampaignAccrualService.Approval(a.getTrial().payoutKopecks(), 0L), false, false));
                    }
                    return Optional.ofNullable(a.getApplicationId()).flatMap(applications::getById)
                            .filter(app -> app.getStatus() == ApplicationStatus.PENDING)
                            .map(app -> draft(a, replyId, percent, reason, accrual.previewBreakdown(app),
                                    app.submittedBySnapshot() && app.reservedRate() > app.creditableRate(),
                                    app.isBrandSubmission()));
                }));
    }

    private Reduction draft(ModerationAssignment assignment, long replyId, int percent, String reason,
                             CampaignAccrualService.Approval preview, boolean bonuses, boolean brand) {
        assignment.setReductionWorkId(brand ? assignment.getApplicationId() : null);
        assignment.setReductionVideoAmount(brand ? preview.video() : null);
        assignment.setReductionSeriesAmount(brand ? preview.seriesBonus() : null);
        assignment.setReductionReplyId(replyId);
        assignment.setPayoutReductionPercent(percent);
        assignment.setReason(reason.strip());
        return new Reduction(assignment.getId(), assignment.getApplicationPublicId(), replyId, percent,
                assignment.getReason(), preview.total(),
                Math.addExact(PayoutCalculator.afterReduction(preview.video(), percent), preview.seriesBonus()), bonuses);
    }

    /** Предыдущая карточка стала недействительной. Привязываем новый расчёт к
     * сообщению с предыдущей карточкой, чей номер новее исходного ответа. */
    public Optional<Reduction> refreshReduction(long assignmentId, long telegramId, long previous, long messageId) {
        if (messageId <= previous) return Optional.empty();
        return tx.execute(status -> {
            var assignment = ownActive(assignmentId, telegramId);
            if (assignment == null || assignment.isTrial() || !Objects.equals(assignment.getChatId(), telegramId)
                    || !Objects.equals(assignment.getReductionReplyId(), previous)
                    || assignment.getPayoutReductionPercent() == null) return Optional.empty();
            return applications.getById(assignment.getApplicationId())
                    .filter(app -> app.isBrandSubmission() && app.getStatus() == ApplicationStatus.PENDING)
                    .map(app -> draft(assignment, messageId, assignment.getPayoutReductionPercent(), assignment.getReason(),
                            accrual.previewBreakdown(app), false, true));
        });
    }

    public boolean cancelReduction(long assignmentId, long telegramId, long replyId) {
        return Boolean.TRUE.equals(tx.execute(status -> {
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
        record Skipped(ModerationAssignment assignment, Long prompt) {}
        Skipped skipped;
        try {
            skipped = tx.execute(status -> {
                ModerationAssignment a = ownActive(assignmentId, telegramId);
                if (a == null || !Objects.equals(a.getChatId(), telegramId) || a.getMessageId() == null
                        || (reductionReplyId == null ? !Objects.equals(a.getMessageId(), messageId)
                            : !reductionReplyId.equals(a.getReductionReplyId()))) {
                    return null;
                }
                // Та же блокировка отклика, что при решении на сайте. Версия назначения
                // защищает от параллельного решения, отзыва теста и повторного нажатия.
                if (!a.isTrial() && applications.getByIdForUpdate(a.getApplicationId())
                        .filter(app -> app.getStatus() == ApplicationStatus.PENDING).isEmpty()) {
                    return null;
                }
                Instant now = Instant.now();
                if (!a.getExpiresAt().isAfter(now)) {
                    return null;
                }
                Long prompt = a.getInputPromptId();
                a.close(Status.SKIPPED, now);
                return new Skipped(a, prompt);
            });
        } catch (OptimisticLockingFailureException e) {
            return Outcome.fail("Заявка изменилась. Проверьте последнее сообщение");
        }
        if (skipped == null) {
            return Outcome.fail("Заявка закрыта или кнопка устарела");
        }
        kick();
        if (telegram.enabled()) {
            removeMessages(skipped.assignment(), null);
            if (skipped.prompt() != null) {
                client().deleteMessage(telegramId, skipped.prompt());
            }
        }
        return new Outcome(true, skipped.assignment().isTrial()
                ? "Тестовая заявка пропущена" : "Ролик возвращён в очередь без отказа");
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
                    if (percent != null) {
                        var expected = new ApplicationService.ReductionTerms(assignment.getReductionWorkId(),
                                assignment.getReductionVideoAmount(), assignment.getReductionSeriesAmount());
                        applicationService.approveWithReduction(assignment.getApplicationId(), percent, explanation, moderator,
                                expected);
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
        } catch (ApplicationService.ChangedReduction e) {
            return new Outcome(false, e.getReason(), true);
        } catch (ResponseStatusException e) {
            // ролик решили на сайте или отозвали между показом и нажатием
            kick();
            return Outcome.fail(e.getReason() != null ? e.getReason() : "Ролик уже не ждёт модерации");
        }
        if (decided == null) {
            return Outcome.fail(replyId == null ? "Заявка уже закрыта" : "Подтверждение устарело");
        }
        if (decided.sent() != null) {
            closeCard(decided.chatId(), decided.sent(), decided.card(), decided.verdict());
        }
        kick();
        return new Outcome(true, decision == ApplicationStatus.REJECTED ? "Отклонено"
                : replyId != null ? "Принято со снижением" : "Принято");
    }

    /** При смене действия предыдущий ввод и кнопки подтверждения становятся недействительны. */
    public boolean resetInput(long assignmentId, long telegramId) {
        return Boolean.TRUE.equals(tx.execute(status -> {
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
            Optional<ModerationAssignment> active = assignments.findFirstByModeratorIdAndStatus(moderatorId, Status.ACTIVE);
            active.ifPresent(a -> a.close(Status.CANCELLED, Instant.now()));
            return active;
        });
        released.ifPresent(assignment -> removeMessages(assignment, note));
        kick();
    }

    void removeMessages(ModerationAssignment assignment, String note) {
        Long chatId = assignment.getChatId();
        if (chatId == null) {
            return;
        }
        if (assignment.getMessageId() != null) {
            client().deleteMessage(chatId, assignment.getMessageId());
        }
        if (assignment.separateStatsMessageId() != null) {
            client().deleteMessage(chatId, assignment.separateStatsMessageId());
        }
        if (note != null) {
            safeSend(chatId, note);
        }
    }

    private void closeCard(long chatId, Sent sent, ModerationCard.Data card, String verdict) {
        // An older delivery does not pin the proof version. Never reattach a cached recording to a verdict.
        if (card.brand() && sent.media().hasRecording()) {
            if (!client().deleteMessage(chatId, sent.messageId())) client().editMarkup(chatId, sent.messageId(), null);
            safeSend(chatId, ModerationCard.closed(card, ModerationCard.Media.LINKS, verdict));
            return;
        }
        String text = ModerationCard.closed(card, sent.media(), verdict);
        long messageId = sent.messageId();
        switch (sent.media()) {
            case BOTH -> {
                if (sent.videoId() == null || sent.recordingId() == null
                        || !client().editReview(chatId, messageId, sent.videoId(), sent.recordingId(), text)) {
                    client().editMarkup(chatId, messageId, null);
                }
            }
            case VIDEO, RECORDING -> {
                if (!client().editCaption(chatId, messageId, text, null)) {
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

    private void safeSend(long chatId, String html) {
        try {
            client().sendMessage(chatId, html, null, null);
        } catch (RuntimeException e) {
            log.debug("Модерация: сообщение в чат {} не ушло: {}", chatId, e.getMessage());
        }
    }
}
