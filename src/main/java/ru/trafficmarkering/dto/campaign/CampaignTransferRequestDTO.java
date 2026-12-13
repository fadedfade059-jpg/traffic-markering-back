package ru.trafficmarkering.dto.campaign;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * Кому передать объявление: id пользователя из списка супер-админа. budgetKopecks — сколько сразу
 * зарезервировать под объявление из кошелька получателя (null или 0 — передать без бюджета, на паузе)
 */
public record CampaignTransferRequestDTO(
        @NotNull(message = "Не указан получатель") Long userId,
        @PositiveOrZero(message = "Бюджет не может быть отрицательным") Long budgetKopecks
) {

    public CampaignTransferRequestDTO(Long userId) {
        this(userId, null);
    }
}
