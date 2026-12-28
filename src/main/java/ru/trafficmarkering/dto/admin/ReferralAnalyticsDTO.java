package ru.trafficmarkering.dto.admin;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/** Только агрегаты. Денежные поля доступны супер-администратору, суммы в центах США. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReferralAnalyticsDTO(Instant from, Instant to, Counts total, List<ByRole> roles,
                                   List<BySource> sources, List<ByRate> rates, List<ByOffer> offers) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Counts(long registered, long activated, long rewardedPeople, long rewards, Money money) {}

    /** База фактических начислений из referral_reward, без сетевой платы. */
    public record Money(long commissionKopecks, long rewardKopecks, long netKopecks) {
        public static Money of(long commission, long reward) {
            return new Money(commission, reward, commission - reward);
        }
    }

    public record ByRole(String ownerRole, String referralRole, Counts counts) {}
    public record BySource(String source, Counts counts) {}
    public record ByRate(String operation, Integer rateBps, long rewards, Money money) {}
    public record ByOffer(String publicId, String title, Money money) {}
}
