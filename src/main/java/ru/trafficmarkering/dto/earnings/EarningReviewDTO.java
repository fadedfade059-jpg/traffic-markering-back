package ru.trafficmarkering.dto.earnings;

import java.util.UUID;

/** Подтверждение конкретного расчёта. Все суммы в центах вычисляет сервер. */
public record EarningReviewDTO(
        UUID applicationId, UUID campaignId, Long applicationVersion,
        long previousViews, long calculatedViews,
        long previousKopecks, long totalKopecks, long creditedKopecks, long creditNowKopecks
) {
}
