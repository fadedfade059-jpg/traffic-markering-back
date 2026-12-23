package ru.trafficmarkering.dto.campaign;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/** Условия подтверждения сверяются с БД. Клиент не назначает новый бюджет. */
public record CampaignHandoffRequestDTO(
        @NotNull @Positive Long userId,
        @NotNull @Positive Long expectedOwnerId,
        @NotNull @PositiveOrZero Long expectedVersion,
        @NotNull @PositiveOrZero Long expectedBudgetKopecks,
        @NotNull @PositiveOrZero Long expectedSpentKopecks,
        @NotNull @PositiveOrZero Integer expectedApplicationsCount,
        @Null(message = "При передаче с историей новый бюджет не указывают") Long budgetKopecks
) {
}
