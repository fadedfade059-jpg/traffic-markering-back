package ru.trafficmarkering.dto.partner;

import io.swagger.v3.oas.annotations.media.Schema;

import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.partner.PartnerLevels.Level;
import java.math.BigDecimal;
import java.util.List;

@Schema(description = "Партнёрская программа: условия, код приглашения и что принесли приглашённые")
public record PartnerDTO(
        @Schema(description = "Подключена ли программа") boolean active,
        @Schema(description = "Код приглашения для ссылки на лендинг; null — программа не подключена", example = "K7Q2M9XA") String code,
        @Schema(description = "Когда подключена, ISO-8601; null — не подключена") String joinedAt,
        @Schema(description = "Комиссия платформы с пополнений и выводов, %", example = "10") BigDecimal commissionPercent,
        @Schema(description = "Текущая доля за рекламодателей в процентах для старых клиентов API", example = "10") BigDecimal partnerSharePercent,
        @Schema(description = "Подтверждённые регистрации обеих ролей") int invitedCount,
        @Schema(description = "Выполнили первое целевое действие") int activeCount,
        @Schema(description = "Заработано за всё время, в центах") long earnedKopecks,
        @Schema(description = "Все приглашённые, новые сверху") List<PartnerReferralDTO> referrals,
        @Schema(description = "Все начисления, новые сверху") List<PartnerRewardDTO> rewards,
        String ownerName,
        Role ownerRole,
        int paidCount,
        List<Group> groups
) {
    public record Group(Role role, int activeCount, int invitedCount, int paidCount, long earnedKopecks,
                        int rateBps, boolean legacy, List<Level> levels) {}
}
