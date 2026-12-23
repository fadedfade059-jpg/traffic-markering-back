package ru.trafficmarkering.service.application.impl;

import ru.trafficmarkering.service.application.video.VideoSubmission;
import ru.trafficmarkering.service.application.video.VideoValidator;
import ru.trafficmarkering.service.notify.ApplicationNotifications;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.dto.application.ApplicationCreateRequestDTO;
import ru.trafficmarkering.dto.application.ApplicationDTO;
import ru.trafficmarkering.dto.application.ApplicationRevisionRequestDTO;
import ru.trafficmarkering.dto.application.ApplicationRevisionUploadRequestDTO;
import ru.trafficmarkering.dto.application.ApplicationStatusUpdateRequestDTO;
import ru.trafficmarkering.dto.application.ApplicationVideoRequestDTO;
import ru.trafficmarkering.dto.application.ViewSnapshotDTO;
import ru.trafficmarkering.dto.application.ViewsUpdateRequestDTO;
import ru.trafficmarkering.dto.file.PresignUploadResponseDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.application.CountryViewsConverter;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.profile.CreatorProfile;
import ru.trafficmarkering.repository.ApplicationDeleter;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.GetterCreatorProfile;
import ru.trafficmarkering.repository.GetterViewSnapshot;
import ru.trafficmarkering.repository.SaverApplication;
import ru.trafficmarkering.repository.SaverViewSnapshot;
import ru.trafficmarkering.service.application.ApplicationService;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.service.fraud.CreatorTrustService;
import ru.trafficmarkering.service.fraud.FraudCheckService;
import ru.trafficmarkering.service.topgift.TopgiftRegistry;
import ru.trafficmarkering.service.views.ViewsSyncService;
import ru.trafficmarkering.util.PublicIdGenerator;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Отклики креаторов. Здесь же живут все проверки «кому что можно»: креатор распоряжается
 * своим откликом, заказчик — откликами на свои объявления.
 * Методы транзакционные: связи отклика (объявление, креатор) ленивые, а DTO собирается
 * из них же — вне транзакции маппинг падал бы на LazyInitializationException.
 */
@Service
@RequiredArgsConstructor
class ApplicationServiceImpl implements ApplicationService {

    static final String SNAPSHOT_FLOW_HINT = "По этому объявлению ролик подаётся через расчёт: возьмите оффер в работу, "
            + "выложите ролик и нажмите «Рассчитать» — просмотры зафиксируются на момент подачи";

    /** Что заказчику разрешено выставить: PENDING отклик получает при создании и обратно не возвращается */
    private static final Set<ApplicationStatus> CUSTOMER_DECISIONS =
            EnumSet.of(ApplicationStatus.APPROVED, ApplicationStatus.REJECTED, ApplicationStatus.COMPLETED);

    private static final Set<ApplicationStatus> MODERATION_DECISIONS =
            EnumSet.of(ApplicationStatus.APPROVED, ApplicationStatus.REJECTED);

    private final GetterApplication getterApplication;
    private final SaverApplication saverApplication;
    private final ApplicationDeleter applicationDeleter;
    private final GetterCampaign getterCampaign;
    private final GetterCreatorProfile getterCreatorProfile;
    private final CurrentUserService currentUserService;
    private final CampaignAccrualService campaignAccrualService;
    private final GetterViewSnapshot getterViewSnapshot;
    private final SaverViewSnapshot saverViewSnapshot;
    private final CreatorTrustService creatorTrustService;
    private final FraudCheckService fraudCheckService;
    private final VideoValidator videoValidator;
    private final ApplicationNotifications notifications;
    private final PlacementDtos placementDtos;
    private final ViewsSyncService viewsSyncService;
    private final TopgiftRegistry topgiftRegistry;
    private final FraudProperties fraudProperties;
    private final ApplicationRevisions revisions;

    @Override
    @Transactional
    public ApplicationDTO apply(ApplicationCreateRequestDTO request) {
        User creator = currentUserService.require(Role.CREATOR);
        // FOR SHARE: отклики идут параллельно друг с другом, но не с передачей объявления (FOR UPDATE) —
        // передача увидит этот отклик или он увидит объявление уже у нового владельца
        Campaign campaign = getterCampaign.getByIdForShare(request.getCampaignId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Объявление не найдено: " + request.getCampaignId()));

        requireAcceptingApplications(campaign);
        // ADMIN проходит проверку роли выше, поэтому теоретически может оказаться и заказчиком
        if (Objects.equals(campaign.getCustomer().getId(), creator.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Нельзя откликнуться на собственное объявление");
        }
        requireNotBlocked(creator);

        String rawVideoUrl = trimToNull(request.getVideoUrl());
        if (rawVideoUrl != null && campaign.paysBySnapshot()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, SNAPSHOT_FLOW_HINT);
        }
        if (rawVideoUrl == null) {
            Optional<Application> inProgress = getterApplication.getInProgress(campaign.getId(), creator.getId());
            if (inProgress.isPresent()) {
                return toDto(inProgress.get());
            }
        }
        requireVideoLimitNotReached(campaign, creator);

        Application application = Application.builder()
                .publicId(PublicIdGenerator.generateUnique(getterApplication::existsByPublicId))
                .campaign(campaign)
                .creator(creator)
                .comment(trimToNull(request.getComment()))
                .status(ApplicationStatus.IN_PROGRESS)
                .build();
        if (campaign.paysBySnapshot()) {
            // Ставки фиксируем сейчас: креатор берёт оффер на тех условиях, которые видел
            application.setBaseRateKopecks(campaign.getRatePerThousandKopecks());
            application.setLinkBonusKopecks(campaign.offersLink() ? campaign.linkBonus() : 0L);
            application.setPromoBonusKopecks(campaign.offersPromo() ? campaign.promoBonus() : 0L);
            Placements.choose(application, campaign, Boolean.TRUE.equals(request.getWithLink()),
                    Boolean.TRUE.equals(request.getWithPromo()));
        }
        if (rawVideoUrl != null) {
            application.setStatsRecordingKey(StatsRecordings.requireKey(request.getStatsRecordingKey()));
            submitVideo(application, campaign, creator, rawVideoUrl, request.getContentTopic());
        }

        Application saved = saverApplication.save(application);
        if (rawVideoUrl != null) {
            captureAndSubmit(saved, campaign);
        }
        return toDto(saved);
    }

    @Override
    @Transactional
    public ApplicationDTO attachVideo(UUID id, ApplicationVideoRequestDTO request) {
        User creator = currentUserService.require(Role.CREATOR);
        Application application = requireApplication(id);
        if (isForeign(application.getCreator().getId(), creator)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Это чужой отклик");
        }
        if (application.getStatus() != ApplicationStatus.IN_PROGRESS) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Ролик к этой работе уже приложен");
        }
        Campaign campaign = getterCampaign.getByIdForShare(application.getCampaign().getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Объявление не найдено"));
        if (campaign.paysBySnapshot()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, SNAPSHOT_FLOW_HINT);
        }
        requireAcceptingApplications(campaign);
        requireNotBlocked(creator);

        String statsRecordingKey = StatsRecordings.requireKey(request.getStatsRecordingKey());
        submitVideo(application, campaign, creator, request.getVideoUrl().trim(), request.getContentTopic());
        application.setStatsRecordingKey(statsRecordingKey);
        String comment = trimToNull(request.getComment());
        if (comment != null) {
            application.setComment(comment);
        }

        saverApplication.save(application);
        captureAndSubmit(application, campaign);
        return toDto(requireApplication(id));
    }

    @Override
    @Transactional
    public void requestRevision(UUID id, String reason) {
        String text = reason == null ? "" : reason.strip();
        if (text.isBlank() || text.length() > 300 || text.indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Укажите, что исправить в записи, до 300 символов");
        }
        Application application = lockedApplication(id);
        if (application.getStatus() != ApplicationStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Отклик уже не ждёт проверки");
        }
        requireNoRevision(application);
        revisions.request(application, text);
        notifications.revisionRequested(application);
    }

    @Override
    @Transactional(readOnly = true)
    public PresignUploadResponseDTO presignRevision(UUID id, ApplicationRevisionUploadRequestDTO request) {
        User creator = currentUserService.require(Role.CREATOR);
        Application application = requireApplication(id);
        requireOwnRevision(application, creator, request.revisionCount());
        return revisions.presign(application, request.contentType());
    }

    @Override
    @Transactional
    public ApplicationDTO submitRevision(UUID id, ApplicationRevisionRequestDTO request) {
        User creator = currentUserService.require(Role.CREATOR);
        Application application = lockedApplication(id);
        requireOwnRevision(application, creator, request.revisionCount());
        revisions.submit(application, request.statsRecordingKey());
        // В отличие от первой подачи здесь нет замера, смены статуса или пересчёта бюджета.
        return toDto(application).forCreator();
    }

    private Application lockedApplication(UUID id) {
        return getterApplication.getByIdForUpdate(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Отклик не найден"));
    }

    private static void requireOwnRevision(Application application, User creator, Integer round) {
        // Даже служебная роль с правами креатора не может заменить чужое доказательство.
        if (!Objects.equals(application.getCreator().getId(), creator.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Это чужой отклик");
        }
        if (application.getStatus() != ApplicationStatus.PENDING || application.getRevisionRequestedAt() == null
                || !Objects.equals(round, application.getRevisionCount())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Доработка уже закрыта или изменилась. Обновите заявку");
        }
    }

    private static void requireNoRevision(Application application) {
        if (application.getRevisionRequestedAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Дождитесь новой записи статистики от креатора");
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<ApplicationDTO> getMyApplications() {
        User creator = currentUserService.require(Role.CREATOR);
        // Креатору показываем только вердикт: детали правил антифрода — подсказка, как их обходить
        return toDtoList(getterApplication.getByCreatorId(creator.getId())).stream()
                .map(ApplicationDTO::forCreator)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ApplicationDTO> getByCampaignId(UUID campaignId, Long ownerId) {
        Campaign campaign = getterCampaign.getById(campaignId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Объявление не найдено: " + campaignId));
        if (ownerId != null && !Objects.equals(campaign.getCustomer().getId(), ownerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Это чужое объявление");
        }
        // Взятые в работу без ролика заказчику решать не о чем
        List<ApplicationDTO> result = toDtoList(getterApplication.getByCampaignIdOrderByCreatedAt(campaignId).stream()
                .filter(application -> application.getStatus() != ApplicationStatus.IN_PROGRESS)
                .toList());
        // ownerId задан — смотрит заказчик: кто из менеджеров решал, ему не показываем
        return ownerId == null ? result : result.stream().map(ApplicationDTO::withoutModerator).toList();
    }

    @Override
    @Transactional
    public ApplicationDTO updateStatus(UUID id, ApplicationStatusUpdateRequestDTO request) {
        User customer = currentUserService.require(Role.CUSTOMER);
        Application application = requireApplication(id);
        // Решение может менять резерв. Проверяем владельца уже после параллельной передачи.
        Campaign campaign = getterCampaign.getByIdForUpdate(application.getCampaign().getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Кампания не найдена"));
        if (isForeign(campaign.getCustomer().getId(), customer)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Отклик оставлен на чужое объявление");
        }
        if (!CUSTOMER_DECISIONS.contains(request.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Заказчик может только одобрить, отклонить или завершить отклик");
        }
        if (application.getStatus() == ApplicationStatus.IN_PROGRESS) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Креатор ещё не приложил ролик");
        }

        requireNoRevision(application);
        requireCurrentRecording(application, request);
        decide(application, request, customer);
        return toDto(requireApplication(id));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ApplicationDTO> getModerationQueue() {
        currentUserService.require(Role.ADMIN);
        return toDtoList(getterApplication.getAwaitingModeration().stream()
                .filter(application -> application.getRevisionRequestedAt() == null)
                .toList());
    }

    @Override
    @Transactional
    public ApplicationDTO moderate(UUID id, ApplicationStatusUpdateRequestDTO request) {
        User manager = currentUserService.require(Role.ADMIN);
        Application application = requirePending(id, request.getStatus());
        requireCurrentRecording(application, request);
        decide(application, request, manager);
        return toDto(requireApplication(id));
    }

    @Override
    @Transactional
    public void moderateByManager(UUID id, ApplicationStatusUpdateRequestDTO request, Moderator moderator) {
        Application application = requirePending(id, request.getStatus());
        application.setModeratedByModerator(moderator);
        decide(application, request, null);
    }

    @Override
    @Transactional
    public void approveWithReduction(UUID id, int percent, String reason, Moderator moderator) {
        if (moderator == null || percent < 1 || percent > 99 || reason == null
                || reason.isBlank() || reason.strip().length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Укажите снижение от 1 до 99% и причину до 500 символов");
        }
        Application application = requirePending(id, ApplicationStatus.APPROVED);
        application.setPayoutReductionPercent(percent);
        application.setPayoutReductionReason(reason.strip());
        application.setModeratedByModerator(moderator);
        decide(application, new ApplicationStatusUpdateRequestDTO(ApplicationStatus.APPROVED, null), null);
    }

    private static void requireCurrentRecording(Application application, ApplicationStatusUpdateRequestDTO request) {
        // Ранее открытая вкладка могла пережить полный цикл запроса и замены записи.
        // У исходных работ старый клиент не передаёт поле. Бот сверяет версию назначения отдельно.
        if (application.getStatus() == ApplicationStatus.PENDING
                && application.getRevisionCount() != Objects.requireNonNullElse(request.getRevisionCount(), 0)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Запись статистики изменилась. Обновите карточку и проверьте новую запись");
        }
    }

    private Application requirePending(UUID id, ApplicationStatus status) {
        Application application = requireApplication(id);
        if (!MODERATION_DECISIONS.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "На модерации отклик можно только одобрить или отклонить");
        }
        if (application.getStatus() != ApplicationStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Отклик уже не ждёт модерации: " + application.getStatus().getDescription().toLowerCase());
        }
        requireNoRevision(application);
        return application;
    }

    private void decide(Application application, ApplicationStatusUpdateRequestDTO request, User moderator) {
        ApplicationStatus status = request.getStatus();
        String reason = trimToNull(request.getReason());
        if (status == ApplicationStatus.REJECTED && reason == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Укажите причину отказа: её увидит креатор");
        }
        if (application.getStatus() == ApplicationStatus.PENDING || status == ApplicationStatus.REJECTED
                || (application.getStatus() == ApplicationStatus.REJECTED
                    && (status == ApplicationStatus.APPROVED || status == ApplicationStatus.COMPLETED))) {
            application.setModeratedAt(Instant.now());
            application.setModeratedBy(moderator);
            if (moderator != null) {
                // решили на сайте — подпись менеджера из бота больше не про это решение
                application.setModeratedByModerator(null);
            }
        }
        application.setRejectionReason(status == ApplicationStatus.REJECTED ? reason : null);
        ApplicationStatus previous = application.getStatus();
        application.setStatus(status);
        saverApplication.save(application);
        if (previous != status) {
            notifications.decided(application);
        }
        // Статус решает, идут ли по отклику деньги, поэтому бюджет объявления пересчитываем целиком
        campaignAccrualService.recalculate(application.getCampaign());
    }

    @Override
    @Transactional
    public void delete(UUID id) {
        User creator = currentUserService.require(Role.CREATOR);
        Application application = requireApplication(id);
        if (isForeign(application.getCreator().getId(), creator)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Это чужой отклик");
        }
        if (application.getStatus() != ApplicationStatus.PENDING
                && application.getStatus() != ApplicationStatus.IN_PROGRESS) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Отозвать можно только отклик на рассмотрении");
        }
        // Состав работ при передаче должен учитывать и отзыв заявки, и её создание.
        getterCampaign.getByIdForShare(application.getCampaign().getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Кампания не найдена"));
        // Пересчёт не нужен: по неодобренному отклику начислений нет
        applicationDeleter.deleteById(id);
    }

    @Override
    @Transactional
    public ApplicationDTO updateViews(UUID id, ViewsUpdateRequestDTO request) {
        Application application = requireApplication(id);
        Map<String, Long> countryViews = requireValidCountryViews(request);
        Instant capturedAt = Instant.now();
        application.setViews(request.getViews());
        application.setCountryViews(countryViews);
        application.setViewsSyncedAt(capturedAt);
        saverApplication.save(application);
        saverViewSnapshot.save(ApplicationViewSnapshot.builder()
                .application(application)
                .capturedAt(capturedAt)
                .views(request.getViews())
                .countryViews(countryViews)
                .source(ViewSource.MANUAL)
                .build());
        fraudCheckService.check(application);
        campaignAccrualService.recalculate(application.getCampaign());

        return toDto(requireApplication(id));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ViewSnapshotDTO> viewHistory(UUID id) {
        User user = currentUserService.require();
        Application application = requireApplication(id);
        Campaign campaign = application.getCampaign();
        boolean ownCreator = Objects.equals(application.getCreator().getId(), user.getId());
        boolean ownCustomer = campaign.getCustomer() != null
                && Objects.equals(campaign.getCustomer().getId(), user.getId());
        if (!user.getRole().isAdmin() && !ownCreator && !ownCustomer) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Это чужой отклик");
        }
        return getterViewSnapshot.getByApplicationId(id).stream()
                .map(ViewSnapshotDTO::from)
                .toList();
    }

    private Map<String, Long> requireValidCountryViews(ViewsUpdateRequestDTO request) {
        Map<String, Long> countryViews = request.getCountryViews();
        if (countryViews == null) {
            return null;
        }
        boolean malformed = countryViews.entrySet().stream().anyMatch(entry ->
                entry.getKey() == null
                        || !entry.getKey().trim().matches("[A-Za-z]{2}")
                        || entry.getValue() == null
                        || entry.getValue() < 0);
        if (malformed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Просмотры по странам: коды стран из двух букв, значения не меньше нуля");
        }
        Map<String, Long> normalized = CountryViewsConverter.normalize(countryViews);
        long regional = normalized.values().stream().mapToLong(Long::longValue).sum();
        if (regional > request.getViews()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Просмотры по странам не могут превышать общее число просмотров");
        }
        return normalized;
    }

    /** Ролик к обычному отклику: все проверки в {@link VideoValidator}, после них отклик ждёт решения заказчика. */
    private void submitVideo(Application application, Campaign campaign, User creator, String rawVideoUrl,
                             String contentTopic) {
        // Тематику проверяем до ролика: ошибку выбора креатор увидит сразу, без похода на площадку
        ContentTopics.choose(application, campaign, contentTopic);
        videoValidator.check(new VideoSubmission(campaign, creator, application, rawVideoUrl)).applyTo(application);
        // Оффер могли взять в работу задолго до отправки ролика на модерацию.
        application.freezeTerms(campaign);
        application.setSubmittedAt(Instant.now());
        application.setStatus(ApplicationStatus.PENDING);
    }

    /**
     * Просмотры снимаются один раз — при подаче ролика на проверку; дальше их никто не обновляет.
     * Площадка не отдала просмотры — подача не проходит, креатор пробует ещё раз.
     */
    private void captureAndSubmit(Application application, Campaign campaign) {
        // Предварительная проверка может пройти без счётчика (OAuth). Берём именно итоговый замер,
        // а не максимум со старыми просмотрами, сохранённый в самой работе.
        long views = viewsSyncService.captureNow(application.getId()).snapshot().totalViews();
        if (!campaign.paysViews(views)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "У ролика " + views + " просмотров. Для подачи нужно не меньше " + campaign.getMinPaidViews()
                            + ". Подайте ролик ещё раз, когда он наберёт достаточно просмотров.");
        }
        if (!campaign.paysViews(fraudProperties.getNewCreatorMaxPayableViews())
                && creatorTrustService.levelOf(application.getCreator().getId()).capsPayableViews()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ваш лимит оплачиваемых просмотров ниже минимума оффера (" + campaign.getMinPaidViews() + ").");
        }
        // Дату даёт площадка при замере. Конфликт откатывает и замер, и саму подачу до уведомления.
        topgiftRegistry.claim(application.getCampaign().getId(), application.getId(),
                application.getVideoUrl(), application.getVideoPublishedAt());
        notifications.submitted(application);
    }

    private void requireAcceptingApplications(Campaign campaign) {
        if (campaign.getStatus() != CampaignStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Объявление не принимает отклики: " + campaign.getStatus().getDescription().toLowerCase());
        }
        requireWithinPeriod(campaign);
        SubmissionBudget.requireAvailable(campaign);
    }

    private void requireWithinPeriod(Campaign campaign) {
        Instant now = Instant.now();
        if (!campaign.startedBy(now)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Объявление начнёт принимать отклики позже — даты приёма указаны на странице объявления");
        }
        if (campaign.endedBy(now)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Срок действия объявления истёк");
        }
    }

    private void requireNotBlocked(User creator) {
        if (creatorTrustService.levelOf(creator.getId()).blocksApplications()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Аккаунт заблокирован за накрутку просмотров: откликаться на объявления нельзя");
        }
    }

    private void requireVideoLimitNotReached(Campaign campaign, User creator) {
        if (!campaign.limitsVideosPerCreator()) {
            return;
        }
        long submitted = getterApplication.countActiveByCampaignIdAndCreatorId(campaign.getId(), creator.getId());
        if (submitted >= campaign.getMaxVideosPerCreator()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "По этому объявлению от одного креатора принимается не больше "
                            + campaign.getMaxVideosPerCreator() + " " + videosWord(campaign.getMaxVideosPerCreator()));
        }
    }

    private static String videosWord(int count) {
        return count % 10 == 1 && count % 100 != 11 ? "ролика" : "роликов";
    }

    private Application requireApplication(UUID id) {
        return getterApplication.getById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Отклик не найден: " + id));
    }

    /** ADMIN — служебная роль поддержки: чужие объявления и отклики ему открыты. */
    private boolean isForeign(Long ownerId, User user) {
        return !user.getRole().isAdmin() && !Objects.equals(ownerId, user.getId());
    }

    private ApplicationDTO toDto(Application application) {
        return placementDtos.attach(ApplicationDTO.from(application, creatorProfile(application.getCreator().getId())),
                application);
    }

    /**
     * Профили креаторов берём одной пачкой: в DTO из профиля нужен только телеграм,
     * ради него делать запрос на каждую строку списка не за чем.
     */
    private List<ApplicationDTO> toDtoList(List<Application> applications) {
        if (applications.isEmpty()) {
            return List.of();
        }
        List<Long> creatorIds = applications.stream()
                .map(application -> application.getCreator().getId())
                .distinct()
                .toList();
        Map<Long, CreatorProfile> profiles = getterCreatorProfile.getAllByUserIds(creatorIds).stream()
                .collect(Collectors.toMap(profile -> profile.getUser().getId(), Function.identity()));

        return applications.stream()
                .map(application -> placementDtos.attach(
                        ApplicationDTO.withRevisionReason(application, profiles.get(application.getCreator().getId())), application))
                .toList();
    }

    /** Профиль может быть не заполнен — в DTO тогда просто не будет телеграма. */
    private CreatorProfile creatorProfile(Long creatorId) {
        return getterCreatorProfile.getByUserId(creatorId).orElse(null);
    }

    private String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
