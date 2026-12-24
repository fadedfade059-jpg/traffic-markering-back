package ru.trafficmarkering.dto.earnings;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.wallet.PayoutNetwork;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Schema(description = "Кошелёк креатора: сколько доступно к выводу и что уже было")
public record CreatorWalletDTO(
        Long userId,
        @Schema(description = "Доступно к выводу, в центах") Long balanceKopecks,
        @Schema(description = "Зарезервировано в незакрытых заявках на вывод, в центах") Long reservedKopecks,
        @Schema(description = "Выведено по подтверждённым заявкам, в центах") Long paidOutKopecks,
        @Schema(description = "Всего зачислено в кошелёк за просмотры, в центах") Long earnedKopecks,
        @Schema(description = "Начислено по откликам, но ещё не в кошельке: ждёт срока после одобрения или дополнительных проверок, в центах") Long pendingKopecks,
        @Schema(description = "Можно подать заявку хотя бы в одной сети с учётом минимума, комиссий и ограничений") boolean payoutAvailable,
        @Schema(description = "Минимальная сумма заявки на вывод, в центах", example = "1000") Long minPayoutKopecks,
        @Schema(description = "Комиссия платформы с вывода, %: удерживается из суммы заявки", example = "10") BigDecimal commissionPercent,
        @Schema(description = "Сети вывода и дополнительный фиксированный сбор в центах") List<NetworkFee> payoutNetworks,
        String updatedAt,
        @Schema(description = "Остатки начислений по работам, входящие в pendingKopecks") List<Hold> holds,
        @Schema(description = "Партнёрские вознаграждения, зачисленные за всё время, в центах") Long referralEarnedKopecks,
        @Schema(description = "Состав открытых и подтверждённых выплат. При неизвестном составе строка отсутствует")
        List<ReferralPart> payoutReferrals
) {
    public record NetworkFee(PayoutNetwork network, long networkFeeKopecks) {
    }

    public record ReferralPart(@Schema(description = "Публичный код операции выплаты") String publicId,
                               @Schema(description = "Сумма заявки до комиссий, в центах") long grossKopecks,
                               @Schema(description = "Из неё партнёрские вознаграждения до комиссий, в центах")
                               long referralKopecks) {
    }

    public record Hold(String publicId, String campaignTitle, Platform platform, long amountKopecks,
                       Instant approvedAt,
                       @Schema(description = "Конец ожидания после одобрения. Не гарантирует зачисление. "
                               + "Без даты одобрения или при дополнительных условиях — null") Instant availableFrom,
                       @Schema(description = "Всего начислено за работу с учётом снижения, в центах") long accruedKopecks,
                       @Schema(description = "Из начисленного уже зачислено в кошелёк, в центах") long creditedKopecks,
                       @Schema(description = "Процент снижения от 1 до 99, иначе null") Integer payoutReductionPercent,
                       @Schema(description = "Причина снижения для креатора") String payoutReductionReason) {
        public Hold {
            if (payoutReductionPercent == null || payoutReductionPercent < 1 || payoutReductionPercent > 99) {
                payoutReductionPercent = null;
                payoutReductionReason = null;
            }
        }
    }
}
