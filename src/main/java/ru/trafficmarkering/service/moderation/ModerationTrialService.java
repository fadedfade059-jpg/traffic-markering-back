package ru.trafficmarkering.service.moderation;

import ru.trafficmarkering.service.delivery.DeliveryGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.ModerationTrialAccess;
import ru.trafficmarkering.dto.moderation.ModerationTrialDTO;
import ru.trafficmarkering.dto.moderation.ModerationTrialOptions;
import ru.trafficmarkering.dto.moderation.ModerationTrialRequest;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.moderation.ModerationAssignment;
import ru.trafficmarkering.model.moderation.ModerationAssignment.Status;
import ru.trafficmarkering.model.moderation.ModerationTrial;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.ModerationAssignmentRepository;
import ru.trafficmarkering.repository.ModeratorRepository;
import ru.trafficmarkering.service.application.impl.StatsRecordings;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.topgift.TopgiftRegistry;
import ru.trafficmarkering.util.PayoutCalculator;
import ru.trafficmarkering.util.SnapshotPayout;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

/** Проверка в том же боте, но без записи в application, брони бюджета и уведомлений настоящим авторам. */
@Service
@RequiredArgsConstructor
public class ModerationTrialService {
    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryGuard guard = DeliveryGuard.standard();


    private static final long DEFAULT_RATE = 100L;
    private final CurrentUserService currentUser;
    private final ModerationTrialAccess access;
    private final GetterCampaign campaigns;
    private final ModeratorRepository moderators;
    private final ModerationAssignmentRepository assignments;
    private final ModerationTelegram telegram;
    private final ModerationQueue queue;
    private final TrialVideoResolver videos;
    private final TopgiftRegistry topgiftRegistry;
    private final TransactionTemplate tx;

    private record Submission(ModerationTrialDTO dto, ModerationQueue.Claim claim) {
    }

    @Transactional(readOnly = true)
    public ModerationTrialOptions options() {
        if (!currentUser.require(Role.ADMIN).getRole().implies(access.requiredRole())) {
            return new ModerationTrialOptions(false, false, null, List.of());
        }
        var busy = assignments.findByStatus(Status.ACTIVE).stream()
                .map(assignment -> assignment.getModerator().getId()).collect(Collectors.toSet());
        var recipients = moderators.findByEnabledTrueOrderByUsername().stream()
                .filter(m -> m.hasPrivateChat() && guard.allowsChat(m.getChatId()))
                .map(m -> new ModerationTrialOptions.Recipient(m.getUsername(), busy.contains(m.getId())))
                .toList();
        return new ModerationTrialOptions(true, telegram.enabled(), telegram.username(), recipients);
    }

    public ModerationTrialDTO submit(ModerationTrialRequest request) {
        Long owner = currentUser.require(access.requiredRole()).getId();
        if (!telegram.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Бот модерации не подключён");
        }
        String username = ModeratorRoster.normalize(request.moderatorUsername());
        if (username == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Выберите менеджера из списка");
        }
        String stats = request.statsRecordingKey() == null ? null : StatsRecordings.requireKey(request.statsRecordingKey());
        // На тестовом сервере можно воспроизвести блокировку даже без своего аккаунта или ролика.
        if (access.requiredRole() == Role.ADMIN) {
            topgiftRegistry.checkLink(request.campaignId(), request.videoUrl());
        }
        // Счётчик площадки запрашиваем вне транзакции. Тестовые просмотры никогда не попадут в расчётный контур.
        var video = videos.resolve(request.videoUrl(), request.views());
        Submission submission;
        try {
            submission = tx.execute(status -> {
                Moderator moderator = moderators.findByUsername(username).filter(Moderator::isEnabled)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Менеджера нет в списке"));
                if (!moderator.hasPrivateChat()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала отправьте /start боту модерации");
                }
                if (!guard.allowsChat(moderator.getChatId())) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Получатель не разрешён для тестовой отправки");
                }
                if (assignments.existsByModeratorIdAndStatus(moderator.getId(), Status.ACTIVE)) {
                    throw busy();
                }
                Instant now = Instant.now();
                ModerationAssignment assignment = assignments.saveAndFlush(ModerationAssignment.builder()
                        .trialOwnerId(owner).trial(sample(request, video, stats))
                        .applicationPublicId("TEST-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT))
                        .moderator(moderator).chatId(moderator.getChatId()).status(Status.ACTIVE)
                        .assignedAt(now).expiresAt(queue.initialDeadline(now)).build());
                return new Submission(ModerationTrialDTO.from(assignment), queue.trialClaim(assignment));
            });
        } catch (DataIntegrityViolationException conflict) {
            // Реальный отклик мог занять менеджера между проверкой и INSERT. Не вытесняем его.
            if (String.valueOf(conflict.getMostSpecificCause().getMessage()).contains("ux_moderation_assignment_active_moderator")) {
                throw busy();
            }
            throw conflict;
        }
        queue.sendAsync(submission.claim());
        return submission.dto();
    }

    private static ResponseStatusException busy() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "У менеджера уже есть заявка. Завершите её или выберите другого.");
    }

    private ModerationTrial sample(ModerationTrialRequest request, TrialVideoResolver.Video video, String stats) {
        long views = video.views() == null ? 0L : video.views();
        if (request.campaignId() == null) {
            return new ModerationTrial(null, "Без оффера", null, null, video.url(), video.platform(), stats,
                    video.views(), DEFAULT_RATE, PayoutCalculator.accrual(views, DEFAULT_RATE, Long.MAX_VALUE));
        }
        Campaign campaign = campaigns.getById(request.campaignId()).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Оффер не найден"));
        String topic = null;
        long rate;
        if (campaign.hasContentRates()) {
            var selected = campaign.contentRate(request.contentTopic()).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.BAD_REQUEST, "Выберите тематику этого оффера"));
            topic = selected.getName();
            rate = selected.getRatePerThousandKopecks();
        } else {
            rate = campaign.getRatePerThousandKopecks() == null ? 0L : campaign.getRatePerThousandKopecks();
        }
        // У тестового автора нет надбавок за размещение и персонального лимита доверия.
        long billable = campaign.paysBySnapshot() ? SnapshotPayout.billableViews(views, null) : views;
        long paid = campaign.paysViews(billable) ? campaign.capPaidViews(billable) : 0L;
        long amount = campaign.paysBySnapshot()
                ? Math.min(campaign.remainingKopecks(), SnapshotPayout.reward(paid, rate, campaign.getMaxRewardPerVideoKopecks()))
                : PayoutCalculator.accrual(paid, rate, campaign.remainingKopecks());
        return new ModerationTrial(campaign.getId(), campaign.displayTitle(), campaign.getModerationMemo(), topic,
                video.url(), video.platform(), stats, video.views(), rate, amount);
    }

    @Transactional(readOnly = true)
    public List<ModerationTrialDTO> recent() {
        Long owner = currentUser.require(access.requiredRole()).getId();
        return assignments.trials(owner, PageRequest.of(0, 20)).stream().map(ModerationTrialDTO::from).toList();
    }

    public void cancel(long id) {
        Long owner = currentUser.require(access.requiredRole()).getId();
        ModerationAssignment removed = tx.execute(status -> {
            var assignment = assignments.findById(id).filter(a -> owner.equals(a.getTrialOwnerId()) && a.isTrial())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Тестовая заявка не найдена"));
            if (!assignment.active()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Тестовая заявка уже закрыта");
            }
            assignment.close(Status.CANCELLED, Instant.now());
            return assignment;
        });
        queue.removeMessages(removed, null);
        queue.kick();
    }
}
