package ru.trafficmarkering.repository.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.dto.admin.TrafficLinkDTO;
import ru.trafficmarkering.dto.admin.TrafficLinkDTO.TrafficFunnel;
import ru.trafficmarkering.model.social.SocialLinkMethod;
import ru.trafficmarkering.repository.GetterTrafficLinks;
import ru.trafficmarkering.repository.SaverTrafficLinks;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class TrafficLinkManager implements GetterTrafficLinks, SaverTrafficLinks {

    private final JdbcTemplate jdbc;

    // Группируем каждый вид действий отдельно, иначе несколько соцсетей или роликов
    // одного человека размножат строки регистраций. Один запрос для всех ссылок.
    @Override
    public List<TrafficLinkDTO> list(Instant since, SocialLinkMethod method) {
        return jdbc.query("""
                WITH bounds AS (
                    SELECT coalesce(?::timestamptz, '-infinity') AS since
                ), visits AS (
                    SELECT code, count(*) AS total_visits, count(*) FILTER (WHERE visited_at >= since) AS period_visits
                    FROM traffic_visit CROSS JOIN bounds GROUP BY code
                ), cohort AS (
                    SELECT v.code, r.user_id, r.role, r.registered_at, r.via_telegram, r.returned_after_day
                    FROM traffic_registration r JOIN traffic_visit v USING (event_id) CROSS JOIN bounds
                    WHERE v.visited_at >= since AND v.visited_at > now() - interval '12 months'
                ), registrations AS (
                    SELECT code, count(*) FILTER (WHERE role = 'CREATOR') AS creators,
                           count(*) FILTER (WHERE role = 'CUSTOMER') AS advertisers,
                           count(*) FILTER (WHERE role = 'CREATOR' AND via_telegram) AS tg_creators,
                           count(*) FILTER (WHERE role = 'CUSTOMER' AND via_telegram) AS tg_advertisers,
                           count(*) FILTER (WHERE role = 'CREATOR' AND returned_after_day) AS returned_creators,
                           count(*) FILTER (WHERE role = 'CUSTOMER' AND returned_after_day) AS returned_advertisers
                    FROM cohort GROUP BY code
                ), referrals AS (
                    SELECT c.code,
                           count(*) FILTER (WHERE c.role = 'CREATOR') AS invited_creators,
                           count(a.referral_id) FILTER (WHERE c.role = 'CREATOR') AS activated_creators,
                           count(*) FILTER (WHERE c.role = 'CUSTOMER') AS invited_advertisers,
                           count(a.referral_id) FILTER (WHERE c.role = 'CUSTOMER') AS activated_advertisers
                    FROM cohort c JOIN users u ON u.id = c.user_id AND u.referred_by IS NOT NULL
                    LEFT JOIN referral_activation a ON a.referral_id = c.user_id
                    GROUP BY c.code
                ), accounts AS (
                    SELECT c.code, count(DISTINCT c.user_id) AS connected
                    FROM cohort c JOIN social_account s USING (user_id)
                    WHERE c.role = 'CREATOR' AND s.status = 'ACTIVE' AND s.link_method = ?
                      AND s.connected_at >= c.registered_at
                    GROUP BY c.code
                ), work AS (
                    SELECT c.code, a.creator_id, a.views, a.status IN ('APPROVED','COMPLETED') AS approved,
                           a.status <> 'IN_PROGRESS' AND a.video_url IS NOT NULL AS submitted
                    FROM cohort c JOIN application a ON a.creator_id = c.user_id
                    WHERE c.role = 'CREATOR' AND a.created_at >= c.registered_at
                ), authors AS (
                    SELECT code, count(DISTINCT creator_id) AS took_offer,
                           count(DISTINCT creator_id) FILTER (WHERE submitted) AS sent,
                           count(DISTINCT creator_id) FILTER (WHERE submitted AND approved) AS accepted,
                           count(*) FILTER (WHERE submitted) AS videos,
                           count(*) FILTER (WHERE submitted AND approved) AS approved_videos,
                           sum(views) FILTER (WHERE submitted) AS video_views
                    FROM work GROUP BY code
                ), offers AS (
                    SELECT c.code, o.id, o.customer_id, o.status = 'ACTIVE' AS active
                    FROM cohort c JOIN campaign o ON o.customer_id = c.user_id
                    -- Учитываем текущего владельца. Переданный оффер мог быть создан
                    -- до его регистрации. Передача возможна только до первого отклика.
                    WHERE c.role = 'CUSTOMER'
                ), customers AS (
                    SELECT code, count(DISTINCT customer_id) AS owners,
                           count(DISTINCT customer_id) FILTER (WHERE active) AS running,
                           count(*) AS campaigns, count(*) FILTER (WHERE active) AS active_campaigns
                    FROM offers GROUP BY code
                ), received AS (
                    SELECT o.code, count(*) AS campaign_videos, sum(a.views) AS campaign_views
                    FROM offers o JOIN application a ON a.campaign_id = o.id
                    WHERE a.status <> 'IN_PROGRESS' AND a.video_url IS NOT NULL
                    GROUP BY o.code
                )
                SELECT * FROM traffic_link l LEFT JOIN visits USING (code)
                    LEFT JOIN registrations USING (code) LEFT JOIN accounts USING (code)
                    LEFT JOIN referrals USING (code)
                    LEFT JOIN authors USING (code) LEFT JOIN customers USING (code) LEFT JOIN received USING (code)
                ORDER BY l.created_at DESC, l.code
                """, (rs, row) -> new TrafficLinkDTO(
                rs.getString("code"), rs.getString("name"), rs.getBoolean("enabled"),
                rs.getTimestamp("created_at").toInstant(), rs.getLong("total_visits"), rs.getLong("period_visits"),
                new TrafficFunnel(rs.getLong("creators"), rs.getLong("advertisers"),
                        rs.getLong("tg_creators"), rs.getLong("tg_advertisers"),
                        rs.getLong("returned_creators"), rs.getLong("returned_advertisers"),
                        rs.getLong("connected"), rs.getLong("took_offer"), rs.getLong("sent"), rs.getLong("accepted"),
                        rs.getLong("videos"), rs.getLong("approved_videos"), rs.getLong("video_views"),
                        rs.getLong("owners"), rs.getLong("running"), rs.getLong("campaigns"),
                        rs.getLong("active_campaigns"), rs.getLong("campaign_videos"), rs.getLong("campaign_views"),
                        rs.getLong("invited_creators"), rs.getLong("activated_creators"),
                        rs.getLong("invited_advertisers"), rs.getLong("activated_advertisers")), null),
                since == null ? null : Timestamp.from(since), method.name());
    }

    @Override
    public Optional<Instant> create(String code, String name, String nameKey) {
        return jdbc.query("""
                INSERT INTO traffic_link (code, name, name_key) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING RETURNING created_at
                """, (rs, row) -> rs.getTimestamp(1).toInstant(), code, name, nameKey).stream().findFirst();
    }

    @Override
    public boolean setEnabled(String code, boolean enabled) {
        return jdbc.update("UPDATE traffic_link SET enabled = ? WHERE code = ?", enabled, code) == 1;
    }

    @Override
    public boolean recordVisit(String code, UUID eventId) {
        // Проверка статуса и дедупликация повторной отправки события — в одном запросе.
        return jdbc.update("""
                INSERT INTO traffic_visit (event_id, code)
                SELECT ?, code FROM traffic_link WHERE code = ? AND enabled
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, code) == 1;
    }

    @Override
    public boolean hasRecentVisit(String code, UUID eventId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM traffic_visit
                    WHERE code = ? AND event_id = ? AND NOT registration_consumed
                      AND visited_at BETWEEN now() - interval '30 days' AND now())
                """, Boolean.class, code, eventId));
    }

    @Override
    public long countVisits(Instant fromInclusive, Instant toExclusive) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM traffic_visit WHERE visited_at >= ? AND visited_at < ?
                """, Long.class, Timestamp.from(fromInclusive), Timestamp.from(toExclusive));
    }
}
