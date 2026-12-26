package ru.trafficmarkering.service.campaign.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.brand.BrandBilling;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.SaverApplication;
import ru.trafficmarkering.repository.SaverCampaign;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.service.fraud.CreatorTrustService;
import ru.trafficmarkering.util.PayoutCalculator;
import ru.trafficmarkering.util.SnapshotPayout;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Отклики читаем через репозиторий, а не через ApplicationService: пересчёт зовётся
 * из самого сервиса откликов, и зависимость через сервис замкнулась бы в цикл.
 */
@Service
@RequiredArgsConstructor
class CampaignAccrualServiceImpl implements CampaignAccrualService {

    private final GetterApplication getterApplication;
    private final SaverApplication saverApplication;
    private final SaverCampaign saverCampaign;
    private final CreatorTrustService creatorTrustService;
    private final FraudProperties fraudProperties;
    private final GetterCampaign getterCampaign;
    private final BrandBilling brandBilling;

    @Override
    @Transactional(readOnly = true)
    public long previewApproval(Application candidate) {
        return previewBreakdown(candidate).total();
    }

    @Override
    @Transactional(readOnly = true)
    public Approval previewBreakdown(Application candidate) {
        Campaign campaign = candidate.getCampaign();
        List<Application> applications = getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId());
        return allocate(campaign, applications, trustLevels(applications), candidate).stream()
                .filter(row -> row.application().getId().equals(candidate.getId()))
                .map(row -> new Approval(row.amount(),
                        candidate.isBrandSubmission() ? brandBilling.previewSeriesBonus(candidate) : 0L))
                .findFirst().orElse(new Approval(0L, 0L));
    }

    @Override
    @Transactional
    public void recalculate(Campaign campaign) {
        List<Application> applications = getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId());
        recalculate(campaign, applications, trustLevels(applications));
    }

    @Override
    @Transactional
    public void reconcilePriorCredits() {
        List<Application> affected = getterApplication.getForCreditReconciliation();
        if (affected.isEmpty()) {
            return;
        }
        Map<Long, TrustLevel> trust = trustLevels(affected);
        Map<UUID, List<Application>> groups = affected.stream().collect(Collectors.groupingBy(
                work -> work.getCampaign().getId(), LinkedHashMap::new, Collectors.toList()));
        for (List<Application> applications : groups.values()) {
            recalculate(applications.get(0).getCampaign(), applications, trust);
        }
    }

    private void recalculate(Campaign campaign, List<Application> applications, Map<Long, TrustLevel> trust) {
        long spent = 0L;
        for (Allocation row : allocate(campaign, applications, trust, null)) {
            Application application = row.application();
            spent = Math.addExact(spent, row.amount());
            if (!Objects.equals(application.getAccruedKopecks(), row.amount())
                    || !Objects.equals(application.getPayoutReductionPriorCreditsKopecks(), row.priorCredits())) {
                application.setAccruedKopecks(row.amount());
                application.setPayoutReductionPriorCreditsKopecks(row.priorCredits());
                saverApplication.save(application);
            }
        }
        campaign.setSpentKopecks(spent);
        saverCampaign.save(campaign);
    }

    private record Allocation(Application application, long amount, Long priorCredits) {
    }

    /** Сначала защищаем уже выданное, затем одобренные резервы, и только потом
     * распределяем свободный остаток. Исправление просмотров и отказ в надбавке
     * меняют основание расчёта самой работы. Автоматический флаг удерживает резерв
     * до решения проверяющего, даже если доступ к выплате временно закрыт. */
    private List<Allocation> allocate(Campaign campaign, List<Application> applications,
                                      Map<Long, TrustLevel> trust, Application candidate) {
        long remaining = campaign.getBudgetKopecks() != null ? campaign.getBudgetKopecks() : 0L;
        if (campaign.isBrandAccounts()) {
            long reserved = brandBilling.reserved(campaign.getId());
            // При реальном одобрении выдача уже вышла из резерва. Предпросмотр
            // меняет только расчёт, не затрагивая саму бронь и серию.
            if (candidate != null && candidate.isBrandSubmission() && candidate.getStatus() == ApplicationStatus.PENDING) {
                reserved = Math.max(0L, reserved - candidate.maximumReward(campaign));
            }
            remaining = Math.max(0L, remaining - reserved);
        }
        long paidLater = applications.stream().mapToLong(CampaignAccrualServiceImpl::credited).reduce(0L, Math::addExact);
        // В старых данных необратимые зачисления могут пересекаться с резервами.
        long room = Math.max(0L, remaining - paidLater);
        long[] reserves = new long[applications.size()];
        long protectedLater = paidLater;
        for (int i = 0; i < applications.size(); i++) {
            Application work = applications.get(i);
            long paid = credited(work);
            long extra = Math.min(room, Math.max(0L, protectedAmount(campaign, work, trust) - paid));
            reserves[i] = Math.addExact(paid, extra);
            protectedLater = Math.addExact(protectedLater, extra);
            room -= extra;
        }

        List<Allocation> result = new ArrayList<>();
        for (int i = 0; i < applications.size(); i++) {
            Application stored = applications.get(i);
            protectedLater -= reserves[i];
            boolean preview = candidate != null && stored.getId().equals(candidate.getId());
            Application work = preview ? candidate : stored;
            boolean eligible = preview ? !work.fraudStatus().blocksAccrual() : work.isAccruable();

            // В момент решения вычитаем уже выданное из базы снижения. Если другой ролик позже получит
            // высвободившуюся часть бюджета, его выплата не должна ещё раз уменьшить эту же базу.
            Long priorCredits = work.getPayoutReductionPriorCreditsKopecks();
            if (work.getPayoutReductionPercent() != null && priorCredits == null) {
                priorCredits = protectedLater;
            }
            long available = Math.max(0L, remaining - protectedLater);
            long limit = priorCredits == null ? available : Math.max(0L, remaining - Math.min(priorCredits, protectedLater));
            long requested = eligible ? reward(campaign, work, trust, limit, false) : 0L;
            long amount = Math.max(reserves[i], Math.min(available, requested));
            result.add(new Allocation(work, amount, priorCredits));
            if (preview) {
                break;
            }
            remaining = Math.max(0L, remaining - amount);
        }
        return result;
    }

    private long protectedAmount(Campaign campaign, Application work, Map<Long, TrustLevel> trust) {
        if (work.accrued() <= credited(work)
                || (work.getStatus() != ApplicationStatus.APPROVED
                && work.getStatus() != ApplicationStatus.COMPLETED)) {
            return credited(work);
        }
        if (work.fraudStatus() == FraudStatus.FRAUD) {
            if (work.isFraudReviewed()) return credited(work);
            // До ручного решения не списываем резерв из-за спорного замера.
            // У снимка отдельно проверяем отказ в надбавке по неизменным billingViews.
            if (!work.submittedBySnapshot()) return work.accrued();
        }
        // Лимит доверия и автоматический флаг удерживают выдачу. Явное исправление
        // замера и отказ в бонусе меняют саму сумму, в том числе у старых работ.
        long views = work.submittedBySnapshot() ? work.billingViewsValue() : work.totalViews();
        long maximum = reward(campaign, work, trust, Long.MAX_VALUE, work.getTermsSource() != null);
        return Math.max(work.legacyReserve(views, false), Math.min(work.accrued(), maximum));
    }

    private static long credited(Application work) {
        return work.getCreditedKopecks() != null ? work.getCreditedKopecks() : 0L;
    }

    @Override
    @Transactional
    public void recalculate(UUID campaignId) {
        getterCampaign.getById(campaignId).ifPresent(this::recalculate);
    }

    private Map<Long, TrustLevel> trustLevels(List<Application> applications) {
        return creatorTrustService.levelsOf(
                applications.stream().map(application -> application.getCreator().getId()).distinct().toList());
    }

    private long reward(Campaign campaign, Application application, Map<Long, TrustLevel> trust, long remaining,
                        boolean protecting) {
        boolean snapshot = application.submittedBySnapshot();
        long views = snapshot ? application.billingViewsValue()
                : protecting ? application.totalViews() : payableViews(application, trust.getOrDefault(application.getCreator().getId(), TrustLevel.NEW));
        if (application.getRestoredTotalKopecks() != null) {
            long rate = snapshot ? application.reservedRate() : application.rateFor(campaign);
            return PayoutCalculator.accrual(views, rate, Math.min(remaining, application.getRestoredTotalKopecks()));
        }
        if (remaining <= 0 || !application.qualifies(campaign, views)) {
            return 0L;
        }
        // Для снимка надбавки без отказа занимают бюджет до проверки размещения.
        long paid = application.cappedViews(campaign, views);
        if (application.isBrandSubmission()) {
            // Бонус за серию не зависит от ставки, потолка и снижения за конкретный ролик.
            long bonus = application.getBrandBonusKopecks() == null ? 0L : application.getBrandBonusKopecks();
            return Math.min(remaining, Math.addExact(BrandBilling.videoReward(application), bonus));
        }
        long amount = snapshot
                ? Math.min(remaining, SnapshotPayout.reward(paid, application.reservedRate(),
                        application.maximumReward(campaign)))
                : PayoutCalculator.accrual(paid, application.rateFor(campaign), remaining);
        return PayoutCalculator.afterReduction(amount, application.getPayoutReductionPercent());
    }

    /** Дополнительный лимит действует только для авторов со статусом RESTRICTED. */
    private long payableViews(Application application, TrustLevel level) {
        long views = application.totalViews();
        if (level.capsPayableViews()) {
            return Math.min(views, fraudProperties.getNewCreatorMaxPayableViews());
        }
        return views;
    }
}
