package ru.trafficmarkering.service.earnings.impl;

import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.util.PayoutCalculator;
import ru.trafficmarkering.util.SnapshotPayout;

import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/** Shared read-only projection. Supply snapshots newest first. */
public record EarningsMaturity(int holdDays, long restrictionCap, Supplier<List<ApplicationViewSnapshot>> history) {
    public long amount(Application application, Campaign campaign, TrustLevel trust, Instant matureBefore) {
        // Ранний замер сам по себе не даёт права на зачисление. Не подменяем отсутствующее одобрение датой подачи.
        if (!application.isAccruable() || application.getModeratedAt() == null
                || application.getModeratedAt().isAfter(matureBefore)) {
            return 0L;
        }
        if (application.submittedBySnapshot()) {
            return maturedSnapshotUncredited(application, campaign, trust, application.getModeratedAt());
        }
        long credited = application.getCreditedKopecks() != null ? application.getCreditedKopecks() : 0L;
        if (holdDays <= 0) {
            return application.accrued() - credited;
        }
        List<ApplicationViewSnapshot> snapshots = history.get();
        ApplicationViewSnapshot latest = snapshots.isEmpty() ? null : snapshots.get(0);
        ApplicationViewSnapshot matured = snapshots.stream()
                .filter(snapshot -> snapshot.getCapturedAt() != null && !snapshot.getCapturedAt().isAfter(application.getModeratedAt()))
                .findFirst()
                .orElse(null);
        if (latest == null || matured == null) {
            return 0L;
        }
        long views = Math.min(matured.totalViews(), latest.totalViews());
        if (trust.capsPayableViews()) {
            views = Math.min(views, restrictionCap);
        }
        if (application.getRestoredTotalKopecks() != null) {
            long rate = application.submittedBySnapshot() ? application.creditableRate() : application.rateFor(campaign);
            return PayoutCalculator.accrual(views, rate, application.getRestoredTotalKopecks()) - credited;
        }
        long baseline = application.legacyReserve(views, true);
        if (!application.qualifies(campaign, views)) {
            return baseline - credited;
        }
        long gross = PayoutCalculator.accrual(application.cappedViews(campaign, views), application.rateFor(campaign), Long.MAX_VALUE);
        return Math.max(baseline, maturedAfterReduction(application, gross)) - credited;
    }

    /**
     * Работа «ссылка и промокод»: в кошелёк уходит база и только засчитанные надбавки — условные ждут конца
     * срока размещения. Снимок при подаче созревает за то же окно удержания, что и обычные замеры, а если
     * площадка с тех пор списала просмотры, платим по меньшему — как у обычных откликов.
     */
    private long maturedSnapshotUncredited(Application application, Campaign campaign, TrustLevel trust,
                                           Instant approvedAt) {
        long credited = application.getCreditedKopecks() != null ? application.getCreditedKopecks() : 0L;
        long views = application.billingViewsValue();
        if (holdDays > 0) {
            ApplicationViewSnapshot billing = application.getBillingSnapshot();
            if (billing == null || billing.getCapturedAt() == null || billing.getCapturedAt().isAfter(approvedAt)) {
                return 0L;
            }
            List<ApplicationViewSnapshot> snapshots = history.get();
            if (!snapshots.isEmpty()) {
                Long cap = trust.capsPayableViews() ? restrictionCap : null;
                long latest = SnapshotPayout.billableViews(snapshots.get(0).totalViews(), cap);
                views = Math.min(views, latest);
            }
        }
        if (application.getRestoredTotalKopecks() != null) {
            long rate = application.submittedBySnapshot() ? application.creditableRate() : application.rateFor(campaign);
            return PayoutCalculator.accrual(views, rate, application.getRestoredTotalKopecks()) - credited;
        }
        long baseline = application.legacyReserve(views, true);
        if (!application.qualifies(campaign, views)) {
            return baseline - credited;
        }
        long gross = SnapshotPayout.reward(application.cappedViews(campaign, views), application.creditableRate(),
                application.maximumReward(campaign));
        return Math.max(baseline, maturedAfterReduction(application, gross)) - credited;
    }

    private long maturedAfterReduction(Application application, long matured) {
        // Лимит бюджета в accrued уже снижен. Процент применяем только к заново рассчитанной созревшей части.
        return Math.min(application.accrued(),
                PayoutCalculator.afterReduction(matured, application.getPayoutReductionPercent()));
    }
}
