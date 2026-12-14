package ru.trafficmarkering.dto.earnings;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;

@Schema(description = "Кошелёк креатора: сколько доступно к выводу и что уже было")
public record CreatorWalletDTO(
        Long userId,
        @Schema(description = "Доступно к выводу, в центах") Long balanceKopecks,
        @Schema(description = "Зарезервировано в незакрытых заявках на вывод, в центах") Long reservedKopecks,
        @Schema(description = "Выведено по подтверждённым заявкам, в центах") Long paidOutKopecks,
        @Schema(description = "Всего зачислено в кошелёк за просмотры, в центах") Long earnedKopecks,
        @Schema(description = "Начислено по откликам, но ещё не в кошельке: ждёт окна удержания или ночного зачисления, в центах") Long pendingKopecks,
        @Schema(description = "Хватает ли денег на заявку: доступно не меньше минимальной суммы вывода") boolean payoutAvailable,
        @Schema(description = "Минимальная сумма заявки на вывод, в центах", example = "1000") Long minPayoutKopecks,
        @Schema(description = "Комиссия платформы с вывода, %: удерживается из суммы заявки", example = "10") BigDecimal commissionPercent,
        String updatedAt
) {
}
