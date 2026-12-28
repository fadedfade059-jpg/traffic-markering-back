package ru.trafficmarkering.dto.wallet;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Transfer;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Function;

@Schema(description = "Перевод вне платформы по операции: сеть и адрес, номер транзакции, скриншоты, кто и когда")
public record TransferDTO(
        @Schema(description = "Адрес для старых клиентов, заполнен только для TRC-20") String tronAddress,
        PayoutNetwork network,
        @Schema(description = "Адрес назначения в выбранной сети") String walletAddress,
        @Schema(description = "Сбор за вывод на момент подачи в центах") long networkFeeKopecks,
        @Schema(description = "Курс USDT/USD, зафиксированный при создании заявки (1); null у заявок, созданных до фиксации курса") BigDecimal usdtRate,
        @Schema(description = "Комиссия платформы, в центах: у пополнения платится сверху, у выводов удерживается из суммы") Long commissionKopecks,
        @Schema(description = "Сумма перевода в центах с учётом всех комиссий") Long transferKopecks,
        @Schema(description = "Идентификатор транзакции в выбранной сети") String txId,
        @Schema(description = "Комментарий финансиста") String financeComment,
        @Schema(description = "Почему операция отклонена; null — не отклонена") String rejectReason,
        @Schema(description = "Скриншоты перевода: ключ и временная ссылка") List<ProofDTO> proofs,
        @Schema(description = "Финансист, который провёл или отклонил") String processedByName,
        @Schema(description = "Владелец кошелька: креатор для выплаты, заказчик для пополнения и вывода") Long ownerId,
        String ownerName,
        String ownerEmail,
        Long claimedById,
        String claimedByName,
        String claimedAt,
        boolean trial,
        @Schema(description = "Самое раннее одобрение ролика в выплате, ISO-8601") String approvedAt,
        @Schema(description = "Крайний срок отправки выплаты креатору, ISO-8601") String dueAt,
        String sentAt,
        String confirmedAt,
        String closedAt,
        @Schema(description = "До какого момента заявку на пополнение нужно оплатить, ISO-8601; null — срока нет") String expiresAt
) {
    public record ProofDTO(String key, String url) {
    }

    public static TransferDTO from(Transfer transfer, User owner, Function<String, String> proofUrl) {
        var processedBy = transfer.getProcessedBy();
        var claimedBy = transfer.getClaimedBy();
        var dueAt = transfer.payoutDueAt();
        return new TransferDTO(
                transfer.getNetwork() == PayoutNetwork.TRC20 ? transfer.getTronAddress() : null,
                transfer.getNetwork(),
                transfer.getTronAddress(),
                transfer.getNetworkFeeKopecks(),
                transfer.getUsdtRate(),
                transfer.commission(),
                transfer.transferKopecks(),
                transfer.getTxId(),
                transfer.getFinanceComment(),
                transfer.getRejectReason(),
                transfer.getProofKeys().stream().map(key -> new ProofDTO(key, proofUrl.apply(key))).toList(),
                processedBy != null ? processedBy.getName() : null,
                owner != null ? owner.getId() : null,
                owner != null ? owner.getName() : null,
                owner != null ? owner.getUsername() : null,
                claimedBy != null ? claimedBy.getId() : null,
                claimedBy != null ? claimedBy.getName() : null,
                transfer.getClaimedAt() != null ? transfer.getClaimedAt().toString() : null,
                transfer.isTrial(),
                transfer != null && transfer.getPayoutApprovedAt() != null ? transfer.getPayoutApprovedAt().toString() : null,
                dueAt != null ? dueAt.toString() : null,
                transfer.getSentAt() != null ? transfer.getSentAt().toString() : null,
                transfer.getConfirmedAt() != null ? transfer.getConfirmedAt().toString() : null,
                transfer.getClosedAt() != null ? transfer.getClosedAt().toString() : null,
                transfer.getExpiresAt() != null ? transfer.getExpiresAt().toString() : null);
    }
}
