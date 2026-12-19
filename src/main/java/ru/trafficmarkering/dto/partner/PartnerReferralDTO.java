package ru.trafficmarkering.dto.partner;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Участник, зарегистрированный по приглашению партнёра")
public record PartnerReferralDTO(
        @Schema(description = "Имя участника") String name,
        @Schema(description = "Когда зарегистрировался, ISO-8601") String joinedAt,
        @Schema(description = "Сколько партнёр заработал на нём, в центах") long earnedKopecks,
        @Schema(description = "Сколько начислений он принёс") int rewardsCount,
        String referralId,
        ru.trafficmarkering.model.Role role,
        String activeAt
) {
}
