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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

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
        Map<Long, TrustLevel> trust = trustLevels(applications);
        // Текущий spent включает и более поздние ролики. При одобрении у этой заявки приоритет перед ними.
        long remaining = campaign.getBudgetKopecks() != null ? campaign.getBudgetKopecks() : 0L;
        for (Application application : applications) {
            if (application.getId().equals(candidate.getId())) {
                return candidate.fraudStatus().blocksAccrual() ? 0L : reward(campaign, candidate, trust, remaining);
            }
            if (application.isAccruable()) {
                remaining -= reward(campaign, application, trust, remaining);
            }
        }
        return 0L;
    }

    @Override
    @Transactional
    public void recalculate(Campaign campaign) {
        long budget = campaign.getBudgetKopecks() != null ? campaign.getBudgetKopecks() : 0L;
        long spent = 0L;

        List<Application> applications = getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId());
        Map<Long, TrustLevel> trust = trustLevels(applications);

        // Порядок важен: бюджет достаётся тем, кто откликнулся раньше
        for (Application application : applications) {
            long accrued = application.isAccruable() ? reward(campaign, application, trust, budget - spent) : 0L;
            spent += accrued;
            // Неодобренным (PENDING, REJECTED) начисление обнуляем: отклик мог быть одобрен,
            // а потом отклонён — старая сумма не должна висеть на нём и в бюджете
            if (!Objects.equals(application.getAccruedKopecks(), accrued)) {
                application.setAccruedKopecks(accrued);
                saverApplication.save(application);
            }
        }

        campaign.setSpentKopecks(spent);
        saverCampaign.save(campaign);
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
