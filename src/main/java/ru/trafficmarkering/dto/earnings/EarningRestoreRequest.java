package ru.trafficmarkering.dto.earnings;

/** Сверенная итоговая сумма за работу, не размер доплаты. Без подтверждения только расчёт. */
public record EarningRestoreRequest(Long verifiedTotalKopecks, String evidence, EarningReviewDTO confirmation) {
}
