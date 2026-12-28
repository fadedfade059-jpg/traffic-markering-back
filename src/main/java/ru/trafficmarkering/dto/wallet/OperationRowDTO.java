package ru.trafficmarkering.dto.wallet;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionType;

@Schema(description = "Строка списка операций: суть, откуда → куда и статус; подробности — отдельной ручкой по publicId")
public record OperationRowDTO(
        @Schema(description = "Публичный номер операции для ссылок", example = "K7Q2M9XA") String publicId,
        @Schema(description = "Тип: TOP_UP, WITHDRAWAL, ALLOCATION, RELEASE, EARNING, PAYOUT, REFERRAL_REWARD, ADMIN_CREDIT") String type,
        @Schema(description = "Что за операция", example = "Начисление за просмотры") String title,
        @Schema(description = "Уточнение: объявление или комментарий; может быть null") String subtitle,
        @Schema(description = "Сумма в центах со знаком относительно кошелька") Long amountKopecks,
        @Schema(description = "Статус: DONE, PENDING, SENT, CONFIRMED, REJECTED, CANCELLED") String status,
        String statusDescription,
        @Schema(description = "Чей кошелёк") String ownerName,
        @Schema(description = "Откуда ушли деньги") FlowPointDTO source,
        @Schema(description = "Куда пришли деньги") FlowPointDTO destination,
        String createdAt,
        PayoutNetwork network,
        @Schema(description = "Сумма к отправке после комиссий в центах") Long transferKopecks,
        Long networkFeeKopecks,
        Long claimedById,
        String claimedByName,
        String claimedAt,
        boolean trial,
        @Schema(description = "Самое раннее одобрение ролика в выплате, ISO-8601") String approvedAt,
        @Schema(description = "Крайний срок отправки выплаты креатору, ISO-8601") String dueAt
) {
    public static OperationRowDTO from(WalletTransaction transaction, Transfer transfer) {
        var campaign = transaction.getCampaign();
        User owner = transaction.getWallet() != null ? transaction.getWallet().getUser() : null;
        MoneyFlowDTO flow = MoneyFlowDTO.of(transaction, transfer);
        String subtitle = campaign != null ? campaign.getTitle()
                : transaction.getType() == WalletTransactionType.PAYOUT ? null : transaction.getComment();
        Transfer payout = transaction.getType() == WalletTransactionType.PAYOUT ? transfer : null;
        User claimedBy = payout != null ? payout.getClaimedBy() : null;
        var dueAt = payout != null ? payout.payoutDueAt() : null;
        return new OperationRowDTO(
                transaction.getPublicId(),
                transaction.getType() != null ? transaction.getType().name() : null,
                transaction.getType() != null ? transaction.getType().getDescription() : null,
                subtitle,
                transaction.getAmountKopecks(),
                transaction.getStatus() != null ? transaction.getStatus().name() : null,
                transaction.getStatus() != null ? transaction.getStatus().getDescription() : null,
                owner != null ? owner.getName() : null,
                flow.source(),
                flow.destination(),
                transaction.getCreatedAt() != null ? transaction.getCreatedAt().toString() : null,
                payout != null ? payout.getNetwork() : null,
                payout != null ? payout.transferKopecks() : null,
                payout != null ? payout.getNetworkFeeKopecks() : null,
                claimedBy != null ? claimedBy.getId() : null,
                claimedBy != null ? claimedBy.getName() : null,
                payout != null && payout.getClaimedAt() != null ? payout.getClaimedAt().toString() : null,
                payout != null && payout.isTrial(),
                payout != null && payout.getPayoutApprovedAt() != null ? payout.getPayoutApprovedAt().toString() : null,
                dueAt != null ? dueAt.toString() : null);
    }
}
