package ru.trafficmarkering.service.campaign.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CampaignProperties;
import ru.trafficmarkering.dto.application.ApplicationDTO;
import ru.trafficmarkering.dto.campaign.CampaignCreateUpdateRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.dto.campaign.CampaignHandoffRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignMaterialDTO;
import ru.trafficmarkering.dto.campaign.CampaignMaterialRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignStatusUpdateRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignTransferRequestDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignMaterial;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.campaign.CampaignTopic;
import ru.trafficmarkering.model.campaign.MaterialKind;
import ru.trafficmarkering.model.campaign.PaymentModel;
import ru.trafficmarkering.model.campaign.ViewRegion;
import ru.trafficmarkering.model.profile.CustomerProfile;
import ru.trafficmarkering.repository.CampaignDeleter;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.GetterCampaignTopic;
import ru.trafficmarkering.repository.GetterCustomerProfile;
import ru.trafficmarkering.repository.SaverCampaign;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.notify.UserNotifier;
import ru.trafficmarkering.service.application.ApplicationService;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.controller.FileController;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.service.campaign.CampaignService;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.wallet.WalletService;
import ru.trafficmarkering.util.MoneyUtil;
import ru.trafficmarkering.util.PromoLinks;
import ru.trafficmarkering.util.PublicIdGenerator;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.HashSet;
import ru.trafficmarkering.model.campaign.CampaignContentRate;
import ru.trafficmarkering.dto.campaign.CampaignContentRateDTO;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
class CampaignServiceImpl implements CampaignService {

    private final GetterCampaign getterCampaign;
    private final GetterCampaignTopic getterCampaignTopic;
    private final SaverCampaign saverCampaign;
    private final CampaignDeleter campaignDeleter;
    private final GetterApplication getterApplication;
    private final GetterCustomerProfile getterCustomerProfile;
    private final CurrentUserService currentUserService;
    private final CampaignAccrualService campaignAccrualService;
    private final ApplicationService applicationService;
    private final FileStorage fileStorage;
    private final WalletService walletService;
    private final CampaignProperties campaignProperties;
    private final UserRepository userRepository;
    private final UserNotifier userNotifier;

    @Override
    @Transactional(readOnly = true)
    public List<CampaignDTO> getMyCampaigns() {
        User customer = currentUserService.require();
        // Все объявления списка принадлежат одному заказчику — профиль достаём один раз
        CustomerProfile profile = customerProfile(customer);
        return getterCampaign.getByCustomerId(customer.getId()).stream()
                .map(campaign -> toDTO(campaign, profile))
                .toList();
    }

    @Override
    @Transactional
    public CampaignDTO startDraft(boolean restart) {
        User customer = currentUserService.require();
        List<Campaign> drafts = unfinishedDrafts(customer);
        if (!restart && !drafts.isEmpty()) {
            return toDTO(drafts.get(0), customerProfile(customer));
        }
        drafts.forEach(this::deleteReleasingBudget);
        Campaign draft = saverCampaign.save(Campaign.builder()
                .publicId(PublicIdGenerator.generateUnique(getterCampaign::existsByPublicId))
                .customer(customer)
                .platforms(EnumSet.copyOf(Platform.acceptingVideos()))
                .viewRegion(ViewRegion.WORLD)
                .spentKopecks(0L)
                .status(CampaignStatus.DRAFT)
                .build());
        return toDTO(draft, customerProfile(customer));
    }

    @Override
    @Transactional
    public CampaignDTO create(CampaignCreateUpdateRequestDTO request) {
        User customer = currentUserService.require();
        CampaignStatus status = request.getStatus() != null ? request.getStatus() : CampaignStatus.DRAFT;
        Campaign campaign = Campaign.builder()
                .publicId(PublicIdGenerator.generateUnique(getterCampaign::existsByPublicId))
                .customer(customer)
                .spentKopecks(0L)
                .status(status)
                .build();
        if (campaign.getStatus() == CampaignStatus.DRAFT && !unfinishedDrafts(customer).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "У вас уже есть незаконченный черновик — дозаполните его или начните заново");
        }
        apply(campaign, request);
        campaign.setStatus(byBudget(campaign, status));
        requireFilledOutsideDraft(campaign);
        Campaign saved = saverCampaign.save(campaign);
        walletService.reallocate(saved, 0L, budgetOf(saved));
        return toDTO(saved, customerProfile(customer));
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignDTO getById(UUID id) {
        Campaign campaign = requireAccessible(id);
        return toDTO(campaign, customerProfile(campaign.getCustomer()));
    }

    @Override
    @Transactional
    public CampaignDTO update(UUID id, CampaignCreateUpdateRequestDTO request) {
        Campaign campaign = requireAccessible(id);
        long previousBudget = budgetOf(campaign);
        requireBudgetCoversSpent(campaign, request.getBudgetKopecks());
        requirePromoTermsKept(campaign, request);
        requirePaidViewsCapNotLowered(campaign, request.getMaxPaidViews());
        apply(campaign, request);
        CampaignStatus next = request.getStatus() != null ? request.getStatus() : campaign.getStatus();
        requireNotBackToDraft(campaign, next);
        if (request.getStatus() == null && waitedForBudget(campaign, previousBudget)) {
            // На паузе стояла только из-за нулевого бюджета — бюджет выделен, запускаем без отдельного «запустить»
            next = CampaignStatus.ACTIVE;
        }
        campaign.setStatus(byBudget(campaign, next));
        requireFilledOutsideDraft(campaign);
        Campaign saved = saverCampaign.save(campaign);
        walletService.reallocate(saved, previousBudget, budgetOf(saved));
        campaignAccrualService.recalculate(saved);
        if (budgetOf(saved) < previousBudget) {
            // До пересчёта старый spent мог не учитывать уже выданное по отклонённому ролику.
            // Исключение откатит и возврат в кошелёк заказчика в этой же транзакции.
            requireBudgetCoversSpent(saved, saved.getBudgetKopecks());
        }
        return toDTO(saved, customerProfile(saved.getCustomer()));
    }

    @Override
    @Transactional
    public CampaignDTO updateStatus(UUID id, CampaignStatusUpdateRequestDTO request) {
        Campaign campaign = requireAccessible(id);
        requireNotBackToDraft(campaign, request.getStatus());
        boolean leavesDraft = campaign.getStatus() == CampaignStatus.DRAFT
                && request.getStatus() != CampaignStatus.DRAFT;
        campaign.setStatus(byBudget(campaign, request.getStatus()));
        if (leavesDraft) {
            requireFilledOutsideDraft(campaign);
        }
        Campaign saved = saverCampaign.save(campaign);
        return toDTO(saved, customerProfile(saved.getCustomer()));
    }

    @Override
    @Transactional
    public void delete(UUID id) {
        Campaign campaign = requireAccessible(id);
        if (getterApplication.countByCampaignId(campaign.getId()) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "По объявлению уже есть отклики — его нельзя удалить. Переведите его в статус «завершено».");
        }
        deleteReleasingBudget(campaign);
    }

    @Override
    @Transactional
    public CampaignDTO handoff(UUID id, CampaignHandoffRequestDTO request) {
        User actor = currentUserService.require(Role.SUPER_ADMIN);
        Campaign campaign = getterCampaign.getByIdForUpdate(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Кампания не найдена"));
        Long ownerId = campaign.getCustomer().getId();
        long budget = budgetOf(campaign);
        List<Application> works = getterApplication.getByCampaignIdOrderByCreatedAt(id);
        if (!ownerId.equals(request.expectedOwnerId())
                || !Objects.equals(campaign.getVersion(), request.expectedVersion())
                || budget != request.expectedBudgetKopecks()
                || !Objects.equals(campaign.getSpentKopecks(), request.expectedSpentKopecks())
                || works.size() != request.expectedApplicationsCount()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Кампания изменилась. Откройте её заново и проверьте владельца, сумму и отклики.");
        }
        if (campaign.getStatus() == CampaignStatus.DRAFT
                || (works.isEmpty() && budget == 0 && !campaign.isHandedOff())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Для черновика или пустой кампании используйте обычную передачу");
        }
        if (campaign.getBudgetKopecks() == null || campaign.getSpentKopecks() > budget) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Перед передачей требуется сверка бюджета");
        }
        if (ownerId.equals(request.userId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Кампания уже у этого заказчика");
        }
        User recipient = userRepository.findForHandoff(request.userId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Заказчик не найден"));
        if (recipient.getRole() != Role.CUSTOMER) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Для передачи с историей выберите пользователя с ролью «Заказчик»");
        }
        if (works.stream().anyMatch(work -> recipient.getId().equals(work.getCreator().getId()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Получатель уже участвовал в этой кампании как креатор");
        }

        // Резерв уже создан. Смена владельца не меняет ни лимит, ни расход, ни условия работ.
        // При повторной передаче защищаем весь текущий лимит вместе с последующими пополнениями.
        campaign.setHandedOff(true);
        campaign.setTransferredBudgetKopecks(budget);
        campaign.setCustomer(recipient);
        Campaign saved = saverCampaign.saveHandoff(campaign, ownerId, actor.getId(), works.size());
        userNotifier.notify(recipient, "Вам передали кампанию с историей",
                "Кампания «" + saved.displayTitle() + "» теперь ваша. Лимит " + MoneyUtil.formatRubles(budget)
                        + ", остаток " + MoneyUtil.formatRubles(saved.remainingKopecks())
                        + ". Баланс кошелька не изменился.",
                "Открыть кампанию", "/app/campaigns/" + saved.getId());
        return toDTO(saved, customerProfile(recipient), works);
    }

    @Override
    @Transactional
    public CampaignDTO transfer(UUID id, CampaignTransferRequestDTO request) {
        currentUserService.require(Role.SUPER_ADMIN);
        // FOR UPDATE: ждём идущие отклики (FOR SHARE) и не пускаем новые до коммита — иначе проверка «нет
        // откликов» ниже пропустит отклик, закоммиченный параллельно, и у переданного объявления он окажется
        Campaign campaign = getterCampaign.getByIdForUpdate(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Объявление не найдено: " + id));
        User recipient = userRepository.findById(request.userId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Пользователь не найден: " + request.userId()));
        if (recipient.getRole() == null || !recipient.getRole().implies(Role.CUSTOMER)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Передать объявление можно только заказчику, а у " + recipient.getName() + " роль «"
                            + (recipient.getRole() != null ? recipient.getRole().getDescription() : "не задана")
                            + "»");
        }
        User owner = campaign.getCustomer();
        if (owner != null && owner.getId().equals(recipient.getId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Объявление уже принадлежит этому заказчику");
        }
        if (campaign.isHandedOff() || campaign.getSpentKopecks() > 0
                || getterApplication.countByCampaignId(campaign.getId()) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Есть отклики или переданный бюджет. Используйте передачу с сохранением истории");
        }
        long budget = request.budgetKopecks() != null ? request.budgetKopecks() : 0L;
        if (budget > 0 && campaign.getStatus() == CampaignStatus.COMPLETED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Объявление завершено — передайте его без бюджета");
        }
        // Всё в одной транзакции: бюджет возвращается в кошелёк прежнего владельца (RELEASE), объявление
        // переходит получателю, и бюджет резервируется уже из его кошелька (ALLOCATION). Не хватит денег у
        // получателя или объявление не готово к запуску — откатывается всё, объявление остаётся как было.
        // Этот путь доступен только без ранее переданного резерва.
        if (budgetOf(campaign) > 0) {
            walletService.reallocate(campaign, budgetOf(campaign), 0L);
            campaign.setBudgetKopecks(0L);
        }
        campaign.setCustomer(recipient);
        if (budget > 0) {
            campaign.setBudgetKopecks(budget);
            campaign.setStatus(CampaignStatus.ACTIVE);
            requireFilledOutsideDraft(campaign);
        } else {
            campaign.setStatus(byBudget(campaign, campaign.getStatus()));
        }
        Campaign saved = saverCampaign.save(campaign);
        if (budget > 0) {
            walletService.reallocate(saved, 0L, budget);
        }
        userNotifier.notify(recipient, "Вам передали кампанию",
                "Кампания «" + saved.displayTitle() + "» теперь ваша. " + transferNote(saved),
                "Открыть кампанию", "/app/campaigns/" + saved.getId());
        return toDTO(saved, customerProfile(recipient));
    }

    private String transferNote(Campaign campaign) {
        if (budgetOf(campaign) > 0) {
            return "Она запущена: под неё зарезервировано " + MoneyUtil.formatRubles(budgetOf(campaign))
                    + " из вашего кошелька.";
        }
        if (campaign.getStatus() == CampaignStatus.DRAFT) {
            return "Её можно дозаполнить и запустить из вашего кабинета.";
        }
        return "Она на паузе, пока нет бюджета: пополните кошелёк и укажите бюджет — кампания запустится сама.";
    }

    @Override
    @Transactional(readOnly = true)
    public List<ApplicationDTO> getApplications(UUID campaignId) {
        User user = currentUserService.require();
        // Сборку DTO отклика не дублируем: она живёт в сервисе откликов.
        // Админу владельца не проверяем — ему открыты чужие объявления
        Long ownerId = user.getRole().isAdmin() ? null : user.getId();
        return applicationService.getByCampaignId(campaignId, ownerId);
    }

    @Override
    @Transactional(readOnly = true)
    public Campaign requireOwned(UUID campaignId, Long customerId) {
        Campaign campaign = getterCampaign.getById(campaignId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Объявление не найдено: " + campaignId));
        User owner = campaign.getCustomer();
        if (owner == null || !owner.getId().equals(customerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Это чужое объявление");
        }
        return campaign;
    }

    /** Админ ходит по чужим объявлениям как по своим — остальным нужно быть владельцем. */
    private Campaign requireAccessible(UUID campaignId) {
        User user = currentUserService.require();
        if (user.getRole().isAdmin()) {
            return getterCampaign.getById(campaignId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "Объявление не найдено: " + campaignId));
        }
        return requireOwned(campaignId, user.getId());
    }

    /**
     * Счётчик откликов и просмотры берём из одного списка: сумму просмотров
     * по одобренным откликам всё равно негде взять, кроме как из самих откликов.
     */
    private CampaignDTO toDTO(Campaign campaign, CustomerProfile customerProfile) {
        return toDTO(campaign, customerProfile, getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()));
    }

    private CampaignDTO toDTO(Campaign campaign, CustomerProfile customerProfile, List<Application> applications) {
        long totalViews = applications.stream()
                .filter(Application::isAccruable)
                .mapToLong(application -> application.getViews() != null ? application.getViews() : 0L)
                .sum();
        return CampaignDTO.from(campaign, campaign.getCustomer(), customerProfile,
                fileStorage.presignedUrl(campaign.getPhotoKey()),
                CampaignMaterials.toDTO(campaign, fileStorage), applications.size(), totalViews);
    }

    private void apply(Campaign campaign, CampaignCreateUpdateRequestDTO request) {
        campaign.setTitle(trimToNull(request.getTitle()));
        // Сохранение старым клиентом не должно сбрасывать подпись баннера.
        if (request.getOrganizationName() != null) {
            campaign.setOrganizationName(trimToNull(request.getOrganizationName().strip()));
        }
        campaign.setDescription(trimToNull(request.getDescription()));
        // Клиенты до появления правил не отправляют это поле даже при полном обновлении.
        if (request.getCreatorRules() != null) {
            var rules = request.getCreatorRules().stream().map(String::strip).toList();
            if (!campaign.getCreatorRules().equals(rules)) {
                campaign.getCreatorRules().clear();
                campaign.getCreatorRules().addAll(rules);
            }
        }
        campaign.setPhotoKey(validPhotoKey(request.getPhotoKey()));
        campaign.setTopic(topicOrNull(request.getTopic()));
        campaign.setRatePerThousandKopecks(request.getRatePerThousandKopecks());
        applyContentRates(campaign, request.getContentRates());
        campaign.setBudgetKopecks(request.getBudgetKopecks());
        campaign.getPlatforms().clear();
        campaign.getPlatforms().addAll(requireAcceptingVideos(request.getPlatforms()));
        if (request.getViewRegion() != null) {
            campaign.setViewRegion(request.getViewRegion());
        }
        campaign.setMinVideoSeconds(request.getMinVideoSeconds());
        campaign.setMinPaidViews(request.getMinPaidViews());
        campaign.setMaxPaidViews(requireMaxNotBelowMin(request.getMinPaidViews(), request.getMaxPaidViews()));
        campaign.setMaxVideosPerCreator(request.getMaxVideosPerCreator());
        campaign.setStartsAt(request.getStartsAt());
        campaign.setEndsAt(requireEndAfterStart(request.getStartsAt(), request.getEndsAt()));
        campaign.getMaterials().clear();
        campaign.getMaterials().addAll(toMaterials(request.getMaterials()));
        applyPromoTerms(campaign, request);
    }

    /**
     * Ставки по тематикам роликов. У взявших оффер ставка зафиксирована при подаче, поэтому тематики можно
     * править и у работающего объявления. Общая ставка становится наибольшей — её видно на доске как «до».
     */
    private void applyContentRates(Campaign campaign, List<CampaignContentRateDTO> requested) {
        campaign.getContentRates().clear();
        if (requested == null || requested.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        for (CampaignContentRateDTO rate : requested) {
            // Тематика из справочника называется так, как в справочнике; основная тематика объявления — первая из них
            CampaignTopic topic = topicOrNull(rate.topicCode());
            String name = topic != null ? topic.getName() : rate.name().strip().replaceAll("\\s+", " ");
            if (!seen.add(CampaignTopic.normalize(name))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Тематика указана дважды: " + name);
            }
            if (topic != null && campaign.getTopic() == null) {
                campaign.setTopic(topic);
            }
            campaign.getContentRates().add(new CampaignContentRate(name, rate.ratePerThousandKopecks(),
                    topic != null ? topic.getCode() : null));
        }
        campaign.setRatePerThousandKopecks(campaign.getContentRates().stream()
                .mapToLong(CampaignContentRate::getRatePerThousandKopecks)
                .max()
                .orElseThrow());
    }

    /**
     * «Ссылка и промокод». Ссылку и код проверяем сразу при сохранении — даже в черновике, чтобы заказчик
     * узнал об опечатке до запуска; обязательность по надбавкам проверяет missingForLaunch.
     */
    private void applyPromoTerms(Campaign campaign, CampaignCreateUpdateRequestDTO request) {
        // null — не менять: у нового объявления это CONTINUOUS
        PaymentModel model = request.getPaymentModel() != null ? request.getPaymentModel() : campaign.paymentModel();
        campaign.setPaymentModel(model);
        if (model != PaymentModel.SNAPSHOT) {
            campaign.setPromoUrl(null);
            campaign.setPromoCode(null);
            campaign.setPromoBenefit(null);
            campaign.setLinkBonusPerThousandKopecks(null);
            campaign.setPromoBonusPerThousandKopecks(null);
            campaign.setPlacementRetentionDays(null);
            campaign.setMaxRewardPerVideoKopecks(null);
            return;
        }
        String url = trimToNull(request.getPromoUrl());
        if (url != null) {
            PromoLinks.validateCampaignUrl(url).ifPresent(error -> {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error);
            });
        }
        String code = trimToNull(request.getPromoCode());
        if (code != null) {
            PromoLinks.validatePromoCode(code).ifPresent(error -> {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error);
            });
        }
        campaign.setPromoUrl(url);
        campaign.setPromoCode(code);
        campaign.setPromoBenefit(trimToNull(request.getPromoBenefit()));
        campaign.setLinkBonusPerThousandKopecks(request.getLinkBonusPerThousandKopecks());
        campaign.setPromoBonusPerThousandKopecks(request.getPromoBonusPerThousandKopecks());
        campaign.setPlacementRetentionDays(request.getPlacementRetentionDays());
        campaign.setMaxRewardPerVideoKopecks(request.getMaxRewardPerVideoKopecks());
    }

    /**
     * Ссылку, промокод и способ оплаты нельзя молча поменять тем, кто уже взял оффер: они разместили
     * прежние, а работы посчитаны по прежним правилам. Ставки менять можно — у взявших оффер они зафиксированы.
     */
    private void requirePromoTermsKept(Campaign campaign, CampaignCreateUpdateRequestDTO request) {
        if (getterApplication.countByCampaignId(campaign.getId()) == 0) {
            return;
        }
        PaymentModel next = request.getPaymentModel() != null ? request.getPaymentModel() : campaign.paymentModel();
        if (next != campaign.paymentModel()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "По объявлению уже есть отклики — способ оплаты не поменять. Запустите новое объявление");
        }
        if (!campaign.paysBySnapshot()) {
            return;
        }
        if (!Objects.equals(campaign.getPromoUrl(), trimToNull(request.getPromoUrl()))
                || !Objects.equals(campaign.getPromoCode(), trimToNull(request.getPromoCode()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Оффер уже взяли креаторы и разместили прежние ссылку и промокод — их не поменять. "
                            + "Если они перестали работать, поставьте объявление на паузу и запустите новое");
        }
    }

    /**
     * Сохраняем прежнюю защиту тех, кто уже взял оффер в работу, но пока не подал ролик.
     * Для отправленных работ предел уже зафиксирован в заявке.
     */
    private void requirePaidViewsCapNotLowered(Campaign campaign, Long requested) {
        if (requested == null) {
            return;
        }
        Long current = campaign.getMaxPaidViews();
        if (current != null && requested >= current) {
            return;
        }
        if (getterApplication.countByCampaignId(campaign.getId()) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "По объявлению уже есть отклики — потолок оплачиваемых просмотров можно только поднять или снять");
        }
    }

    private CampaignTopic topicOrNull(String code) {
        String trimmed = trimToNull(code);
        if (trimmed == null) {
            return null;
        }
        return getterCampaignTopic.getByCode(trimmed)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Тематика не найдена: " + trimmed));
    }

    private List<Campaign> unfinishedDrafts(User customer) {
        return getterCampaign.getByCustomerId(customer.getId()).stream()
                .filter(campaign -> campaign.getStatus() == CampaignStatus.DRAFT)
                .filter(campaign -> getterApplication.countByCampaignId(campaign.getId()) == 0)
                .sorted(Comparator.comparing(Campaign::getUpdatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    private void deleteReleasingBudget(Campaign campaign) {
        if (campaign.isHandedOff()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Кампанию с историей передачи нельзя удалить. Её можно завершить.");
        }
        walletService.releaseBeforeDelete(campaign);
        campaignDeleter.deleteById(campaign.getId());
    }

    /**
     * Запуск с нулевым бюджетом не ошибка, а пауза: заполненных офферов можно завести сколько угодно, креаторам
     * они не видны, пока на них нет денег. Так админ собирает оффер для заказчика и передаёт ему; выделит владелец
     * бюджет — оффер запустится сам (waitedForBudget).
     */
    private CampaignStatus byBudget(Campaign campaign, CampaignStatus requested) {
        return requested == CampaignStatus.ACTIVE && budgetOf(campaign) == 0 ? CampaignStatus.PAUSED : requested;
    }

    private boolean waitedForBudget(Campaign campaign, long previousBudget) {
        return campaign.getStatus() == CampaignStatus.PAUSED && previousBudget == 0 && budgetOf(campaign) > 0;
    }

    private void requireNotBackToDraft(Campaign campaign, CampaignStatus next) {
        if (next == CampaignStatus.DRAFT && campaign.getStatus() != CampaignStatus.DRAFT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Запущенное объявление нельзя вернуть в черновик — поставьте его на паузу");
        }
    }

    private void requireFilledOutsideDraft(Campaign campaign) {
        if (campaign.getStatus() == CampaignStatus.DRAFT) {
            return;
        }
        List<String> missing = campaign.missingForLaunch();
        if (!missing.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Не заполнено: " + String.join(", ", missing)
                            + ". Без этого объявление можно сохранить только черновиком");
        }
        if (budgetOf(campaign) == 0) {
            // Без бюджета объявление не работает: креаторы его не видят, минимум бюджета сверим, когда бюджет появится
            return;
        }
        long minBudgetKopecks = campaignProperties.minBudgetKopecks();
        if (budgetOf(campaign) < minBudgetKopecks) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Минимальный бюджет объявления — " + MoneyUtil.formatRubles(minBudgetKopecks));
        }
    }

    private long budgetOf(Campaign campaign) {
        return campaign.getBudgetKopecks() != null ? campaign.getBudgetKopecks() : 0L;
    }

    private Long requireMaxNotBelowMin(Long minPaidViews, Long maxPaidViews) {
        if (minPaidViews != null && maxPaidViews != null && maxPaidViews < minPaidViews) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Потолок оплачиваемых просмотров меньше порога оплаты");
        }
        return maxPaidViews;
    }

    private Instant requireEndAfterStart(Instant startsAt, Instant endsAt) {
        if (startsAt != null && endsAt != null && endsAt.isBefore(startsAt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Окончание действия объявления раньше его начала");
        }
        return endsAt;
    }

    private List<CampaignMaterial> toMaterials(List<CampaignMaterialRequestDTO> materials) {
        List<CampaignMaterial> result = new ArrayList<>();
        if (materials == null) {
            return result;
        }
        for (CampaignMaterialRequestDTO material : materials) {
            result.add(material.getKind() == MaterialKind.FILE ? fileMaterial(material) : linkMaterial(material));
        }
        return result;
    }

    private CampaignMaterial fileMaterial(CampaignMaterialRequestDTO material) {
        String key = material.getFileKey() == null ? "" : material.getFileKey().trim();
        if (!key.startsWith(FileController.CAMPAIGN_MATERIAL_PREFIX + "/") || key.contains("..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ключ файла не из загрузки материалов: " + key);
        }
        String title = trimToNull(material.getTitle());
        return CampaignMaterial.builder()
                .kind(MaterialKind.FILE)
                .title(title != null ? title : key.substring(key.lastIndexOf('/') + 1))
                .fileKey(key)
                .contentType(trimToNull(material.getContentType()))
                .sizeBytes(material.getSizeBytes())
                .build();
    }

    private CampaignMaterial linkMaterial(CampaignMaterialRequestDTO material) {
        String url = trimToNull(material.getUrl());
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ссылка на материал должна начинаться с http:// или https://");
        }
        String title = trimToNull(material.getTitle());
        return CampaignMaterial.builder()
                .kind(MaterialKind.LINK)
                .title(title != null ? title : url)
                .url(url)
                .build();
    }

    private String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private Set<Platform> requireAcceptingVideos(Set<Platform> platforms) {
        if (platforms == null || platforms.isEmpty()) {
            return EnumSet.noneOf(Platform.class);
        }
        Set<Platform> accepting = Platform.acceptingVideos();
        String unsupported = platforms.stream()
                .filter(platform -> !accepting.contains(platform))
                .map(Platform::getDescription)
                .collect(Collectors.joining(", "));
        if (!unsupported.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Площадка не принимает ролики: " + unsupported);
        }
        return EnumSet.copyOf(platforms);
    }

    private void requireBudgetCoversSpent(Campaign campaign, Long budgetKopecks) {
        long spent = campaign.getSpentKopecks() != null ? campaign.getSpentKopecks() : 0L;
        long budget = budgetKopecks != null ? budgetKopecks : 0L;
        if (budget < campaign.getTransferredBudgetKopecks()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Бюджет нельзя уменьшить ниже переданного лимита "
                            + MoneyUtil.formatRubles(campaign.getTransferredBudgetKopecks()));
        }
        if (budget < spent) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Бюджет нельзя опустить ниже уже начисленного креаторам: " + MoneyUtil.formatRubles(spent));
        }
    }

    private String validPhotoKey(String photoKey) {
        String key = trimToNull(photoKey);
        if (key == null) {
            return null;
        }
        if (!key.startsWith(FileController.CAMPAIGN_PHOTO_PREFIX + "/") || key.contains("..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ключ фотографии не из загрузки объявлений: " + key);
        }
        return key;
    }

    /** Профиль может быть не заполнен — в DTO тогда просто не будет компании. */
    private CustomerProfile customerProfile(User customer) {
        return customer != null
                ? getterCustomerProfile.getByUserId(customer.getId()).orElse(null)
                : null;
    }
}
