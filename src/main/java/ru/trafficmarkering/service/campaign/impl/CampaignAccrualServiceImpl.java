package ru.trafficmarkering.service.campaign.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.model.application.Application;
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

    @Override
    @Transactional(readOnly = true)
    public long previewApproval(Application candidate) {
        Campaign campaign = candidate.getCampaign();
        List<Application> applications = getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId());
        return allocate(campaign, applications, trustLevels(applications), candidate).stream()
                .filter(row -> row.application().getId().equals(candidate.getId()))
                .mapToLong(Allocation::amount)
                .findFirst().orElse(0L);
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

    /** Очерёдность действует на свободные деньги. Зачисления в кошельки уже неотзывны. */
    private List<Allocation> allocate(Campaign campaign, List<Application> applications,
                                      Map<Long, TrustLevel> trust, Application candidate) {
        long remaining = campaign.getBudgetKopecks() != null ? campaign.getBudgetKopecks() : 0L;
        long paidLater = applications.stream().mapToLong(CampaignAccrualServiceImpl::credited).reduce(0L, Math::addExact);
        List<Allocation> result = new ArrayList<>();
        for (Application stored : applications) {
            long paid = credited(stored);
            paidLater -= paid;
            boolean preview = candidate != null && stored.getId().equals(candidate.getId());
            Application work = preview ? candidate : stored;
            boolean eligible = preview ? !work.fraudStatus().blocksAccrual() : work.isAccruable();

            // В момент решения вычитаем уже выданное из базы снижения. Если другой ролик позже получит
            // высвободившуюся часть бюджета, его выплата не должна ещё раз уменьшить эту же базу.
            Long priorCredits = work.getPayoutReductionPriorCreditsKopecks();
            if (work.getPayoutReductionPercent() != null && priorCredits == null) {
                priorCredits = paidLater;
            }
            long available = Math.max(0L, remaining - paidLater);
            long limit = priorCredits == null ? available : Math.max(0L, remaining - priorCredits);
            long requested = eligible ? reward(campaign, work, trust, limit) : 0L;
            long amount = Math.max(paid, Math.min(available, requested));
            result.add(new Allocation(work, amount, priorCredits));
            if (preview) {
                break;
            }
            remaining = Math.max(0L, remaining - amount);
        }
        return result;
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

    private long reward(Campaign campaign, Application application, Map<Long, TrustLevel> trust, long remaining) {
        boolean snapshot = application.submittedBySnapshot();
        long views = snapshot ? application.billingViewsValue()
                : payableViews(application, trust.getOrDefault(application.getCreator().getId(), TrustLevel.NEW));
        if (remaining <= 0 || !campaign.paysViews(views)) {
            return 0L;
        }
        // Для снимка надбавки без отказа занимают бюджет до проверки размещения.
        long paid = campaign.capPaidViews(views);
        long amount = snapshot
                ? Math.min(remaining, SnapshotPayout.reward(paid, application.reservedRate(),
                        campaign.getMaxRewardPerVideoKopecks()))
                : PayoutCalculator.accrual(paid, application.rateFor(campaign), remaining);
        return PayoutCalculator.afterReduction(amount, application.getPayoutReductionPercent());
    }

    /** Новичкам и ограниченным креаторам оплачиваемые просмотры одного ролика режутся потолком. */
    private long payableViews(Application application, TrustLevel level) {
        long views = application.totalViews();
        if (level.capsPayableViews()) {
            return Math.min(views, fraudProperties.getNewCreatorMaxPayableViews());
        }
        return views;
    }
}
