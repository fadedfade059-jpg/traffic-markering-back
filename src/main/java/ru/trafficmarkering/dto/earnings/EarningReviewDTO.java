package ru.trafficmarkering.dto.earnings;

import java.util.UUID;

/** Подтверждение конкретного расчёта. Все суммы в центах вычисляет сервер. */
public record EarningReviewDTO(
        UUID applicationId, UUID campaignId, Long applicationVersion,
        long previousViews, long calculatedViews,
        long previousKopecks, long totalKopecks, long creditedKopecks, long creditNowKopecks,
        String termsSource, Long minPaidViews, Long maxPaidViews, Long currentMinPaidViews, Long currentMaxPaidViews,
        Long maxRewardPerVideoKopecks, long ratePerThousandKopecks, String reason, String submittedAt,
        boolean canRestore, long restorationLimitKopecks, String restorationEvidence, Long campaignVersion
) {
}
