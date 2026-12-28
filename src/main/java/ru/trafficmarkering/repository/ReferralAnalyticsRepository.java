package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO.ByOffer;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO.ByRate;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO.ByRole;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO.BySource;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO.Counts;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO.Money;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Repository
@RequiredArgsConstructor
public class ReferralAnalyticsRepository {
    private final NamedParameterJdbcTemplate db;

    // Разные даты событий. Соединение регистраций с начислениями напрямую размножило бы людей.
    // После отзыва согласия источника уже нет, но бухгалтерская сумма должна сохраниться.
    private static final String REPORT = """
            WITH events AS (
                SELECT u.id AS invited, u.referred_by AS partner_id, 'registration' AS kind,
                       NULL::text AS operation, NULL::integer AS rate, 0 AS commission, 0 AS reward
                FROM users u WHERE u.referred_by IS NOT NULL AND u.verified_at >= :since AND u.verified_at < :until
                UNION ALL
                SELECT a.referral_id, a.partner_id, 'activation', NULL, NULL, 0, 0
                FROM referral_activation a WHERE a.activated_at >= :since AND a.activated_at < :until
                UNION ALL
                SELECT r.referral_id, r.partner_id, 'reward', t.type, r.rate_bps, r.commission_kopecks, r.reward_kopecks
                FROM referral_reward r JOIN wallet_transaction t ON t.id = r.source_transaction_id
                WHERE r.created_at >= :since AND r.created_at < :until
            ), details AS (
                SELECT e.*, p.owner_role, u.referred_role, l.name AS source
                FROM events e JOIN partner p ON p.id = e.partner_id JOIN users u ON u.id = e.invited
                LEFT JOIN traffic_registration tr ON tr.user_id = e.invited
                LEFT JOIN traffic_visit v ON v.event_id = tr.event_id AND v.visited_at > now() - interval '12 months'
                LEFT JOIN traffic_link l ON l.code = v.code
            )
            SELECT owner_role, referred_role, source, operation, rate,
                   CASE WHEN grouping(owner_role) = 0 THEN 'role'
                        WHEN grouping(source) = 0 THEN 'source'
                        WHEN grouping(operation) = 0 THEN 'rate' ELSE 'all' END AS scope,
                   count(*) FILTER (WHERE kind = 'registration') AS registered,
                   count(*) FILTER (WHERE kind = 'activation') AS activated,
                   count(DISTINCT invited) FILTER (WHERE kind = 'reward') AS earners,
                   count(*) FILTER (WHERE kind = 'reward') AS rewards,
                   coalesce(sum(commission),0) AS commission, coalesce(sum(reward),0) AS reward
            FROM details
            GROUP BY GROUPING SETS ((), (owner_role, referred_role), (source), (operation, rate))
            ORDER BY owner_role, referred_role, source, operation, rate
            """;

    // Только выплата за ролики. Несколько кредитов одного оффера сначала объединяем.
    // Разность целых накопленных долей отдаёт остаток последнему офферу без потери центов.
    // Долю партнёра и остаток Offer распределяем отдельно, чтобы ни один остаток не был отрицательным.
    private static final String OFFERS = """
            WITH payouts AS (
                SELECT r.source_transaction_id AS payout, r.reward_kopecks AS reward,
                       r.commission_kopecks - r.reward_kopecks AS net
                FROM referral_reward r JOIN wallet_transaction t ON t.id = r.source_transaction_id
                WHERE t.type = 'PAYOUT' AND r.created_at >= :since AND r.created_at < :until
            ), parts AS (
                SELECT f.payout_id AS payout, c.campaign_id, sum(f.amount_kopecks) AS part
                FROM payouts p JOIN payout_funding f ON f.payout_id = p.payout
                JOIN wallet_transaction c ON c.id = f.credit_id
                JOIN earning_source es ON es.credit_id = c.id
                WHERE c.type = 'EARNING' AND c.status = 'DONE' AND es.application_id IS NOT NULL
                GROUP BY f.payout_id, c.campaign_id
            ), shares AS (
                SELECT p.*, a.campaign_id, coalesce(a.part,1) AS part,
                       sum(coalesce(a.part,1)) OVER (PARTITION BY p.payout ORDER BY a.campaign_id) AS cumulative,
                       sum(coalesce(a.part,1)) OVER (PARTITION BY p.payout) AS whole
                FROM payouts p LEFT JOIN parts a USING (payout)
            )
            SELECT o.public_id, o.title,
                   sum(div(reward * cumulative, whole) - div(reward * (cumulative - part), whole)) AS reward,
                   sum(div(net * cumulative, whole) - div(net * (cumulative - part), whole)) AS net
            FROM shares s LEFT JOIN campaign o ON o.id = s.campaign_id
            GROUP BY o.public_id, o.title ORDER BY reward DESC, o.public_id
            """;

    public ReferralAnalyticsDTO report(Instant from, Instant to, boolean finance, boolean details) {
        var params = Map.of("since", Timestamp.from(from == null ? Instant.EPOCH : from), "until", Timestamp.from(to));
        List<ByOffer> offers = finance && details ? db.query(OFFERS, params, (rs, row) -> {
            long net = rs.getLong("net");
            long reward = rs.getLong("reward");
            return new ByOffer(rs.getString("public_id"), rs.getString("title"), Money.of(net + reward, reward));
        }) : null;
        return db.query(REPORT, params, rs -> {
            List<ByRole> roles = new ArrayList<>();
            List<BySource> sources = new ArrayList<>();
            List<ByRate> rates = new ArrayList<>();
            Counts total = null;
            while (rs.next()) {
                Money money = finance ? Money.of(rs.getLong("commission"), rs.getLong("reward")) : null;
                Counts counts = new Counts(rs.getLong("registered"), rs.getLong("activated"),
                        rs.getLong("earners"), rs.getLong("rewards"), money);
                switch (rs.getString("scope")) {
                    case "all" -> total = counts;
                    case "role" -> roles.add(new ByRole(rs.getString("owner_role"), rs.getString("referred_role"), counts));
                    case "source" -> sources.add(new BySource(rs.getString("source"), counts));
                    case "rate" -> {
                        if (finance && counts.rewards() > 0) {
                            rates.add(new ByRate(rs.getString("operation"), rs.getObject("rate", Integer.class),
                                    counts.rewards(), money));
                        }
                    }
                    default -> throw new IllegalStateException("Неизвестный разрез отчёта");
                }
            }
            return new ReferralAnalyticsDTO(from, to, total, roles, sources, finance ? rates : null, offers);
        });
    }
}
