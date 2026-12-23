package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.dto.admin.DashboardOverviewDTO.Funds;
import ru.trafficmarkering.dto.admin.DashboardOverviewDTO.Period;
import ru.trafficmarkering.dto.admin.DashboardOverviewDTO.Queue;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

@Repository
@RequiredArgsConstructor
public class DashboardOverviewRepository {

    private final NamedParameterJdbcTemplate db;

    // Как в VideoAnalyticsRepository, время создания заменяет отсутствующее время старой подачи.
    // IN_PROGRESS может уже содержать ссылку на ролик для предварительного расчёта.
    private static final String SUBMISSIONS = """
            select creator_id, campaign_id, status, status in ('APPROVED', 'COMPLETED') as approved,
                   coalesce(submitted_at, created_at) as sent_at, views, views_synced_at,
                   submitted_at is not null and billing_views is not null as by_snapshot,
                   accrued_kopecks, credited_kopecks, revision_requested_at
            from application where status <> 'IN_PROGRESS' and video_url is not null
            """;

    // Все источники сводятся к одной строке до объединения. У автора может быть несколько
    // работ с обеих сторон границы, поэтому для связи с прошлым достаточно одного creator_id.
    private static final String PERIOD = """
            with bounds as (
                select coalesce(cast(:since as timestamptz), '-infinity'::timestamptz) as lo,
                       cast(:until as timestamptz) as hi
            ), submissions as not materialized (%s), prior as (
                select distinct creator_id from submissions, bounds where sent_at < lo
            ), videos as (
                select count(distinct s.creator_id) as authors, count(distinct p.creator_id) as returning_authors,
                       count(*) as submitted, count(*) filter (where approved) as approved,
                       count(*) filter (where status = 'PENDING') as pending,
                       count(*) filter (where status = 'REJECTED') as rejected,
                       coalesce(sum(views), 0) as views,
                       coalesce(sum(views) filter (where approved), 0) as approved_views,
                       coalesce(sum(accrued_kopecks) filter (where approved), 0) as accrued
                from submissions s left join prior p on p.creator_id = s.creator_id cross join bounds
                where sent_at >= lo and sent_at < hi
            ), registrations as (
                select count(*) filter (where role = 'CREATOR') as creators,
                       count(*) filter (where role = 'CUSTOMER') as customers
                from users, bounds where verified_at >= lo and verified_at < hi
            ), transfers as (
                select coalesce(sum(tx.amount_kopecks) filter (
                           where (tx.type = 'TOP_UP' and tx.status = 'CONFIRMED') or tx.type = 'ADMIN_CREDIT'
                       ), 0) as top_ups,
                       coalesce(sum(t.commission_kopecks) filter (where tx.status = 'CONFIRMED'), 0) as commission
                from transfer t join wallet_transaction tx on tx.id = t.transaction_id cross join bounds
                where t.confirmed_at >= lo and t.confirmed_at < hi
            )
            select videos.*, registrations.*, transfers.*,
                   (select count(*) from campaign, bounds
                    where status <> 'DRAFT' and created_at >= lo and created_at < hi) as new_campaigns,
                   (select coalesce(sum(amount_kopecks), 0) from wallet_transaction, bounds
                    where type = 'EARNING' and status not in ('REJECTED', 'CANCELLED')
                      and created_at >= lo and created_at < hi) as earning,
                   (select coalesce(sum(reward_kopecks), 0) from referral_reward, bounds
                    where created_at >= lo and created_at < hi) as rewards
            from videos cross join registrations cross join transfers
            """.formatted(SUBMISSIONS);

    public Period period(Instant from, Instant to) {
        var params = new MapSqlParameterSource("since", from == null ? null : Timestamp.from(from))
                .addValue("until", Timestamp.from(to));
        return db.queryForObject(PERIOD, params, (rs, row) -> new Period(
                rs.getLong("creators"), rs.getLong("customers"), rs.getLong("authors"),
                from == null ? null : rs.getLong("returning_authors"),
                rs.getLong("submitted"), rs.getLong("approved"), rs.getLong("pending"), rs.getLong("rejected"),
                rs.getLong("views"), rs.getLong("approved_views"), rs.getLong("accrued"), rs.getLong("new_campaigns"),
                rs.getLong("earning"), rs.getLong("top_ups"), rs.getLong("commission"), rs.getLong("rewards")));
    }

    private static final String QUEUE = """
            with submissions as (%s), work as (
                select *, status = 'PENDING' and revision_requested_at is null as waiting,
                       approved and accrued_kopecks > credited_kopecks as uncredited
                from submissions where sent_at < :until
            )
            select count(*) filter (where waiting) as pending,
                   count(*) filter (where waiting and sent_at < :dayAgo) as over24h,
                   count(*) filter (where waiting and sent_at < :threeDaysAgo) as over72h,
                   min(sent_at) filter (where waiting) as oldest,
                   count(*) filter (where views is null or (views = 0 and views_synced_at is null
                       and not by_snapshot)) as unknown_views,
                   count(*) filter (where uncredited) as unpaid_approved,
                   coalesce(sum(accrued_kopecks - credited_kopecks) filter (where uncredited), 0) as uncredited
            from work
            """.formatted(SUBMISSIONS);

    public Queue queue(Instant to) {
        var params = Map.of("until", Timestamp.from(to), "dayAgo", Timestamp.from(to.minus(Duration.ofHours(24))),
                "threeDaysAgo", Timestamp.from(to.minus(Duration.ofHours(72))));
        return db.queryForObject(QUEUE, params, (rs, row) -> {
            Timestamp oldest = rs.getTimestamp("oldest");
            return new Queue(rs.getLong("pending"), rs.getLong("over24h"), rs.getLong("over72h"),
                    oldest == null ? null : Duration.between(oldest.toInstant(), to).toHours(),
                    rs.getLong("unknown_views"), rs.getLong("unpaid_approved"), rs.getLong("uncredited"));
        });
    }

    private static final String FUNDS = """
            with submissions as (%s), recent as (
                select distinct campaign_id from submissions where sent_at >= :weekAgo and sent_at < :until
            ), offers as (
                select c.customer_id, c.status, c.status = 'ACTIVE' as active, c.handed_off,
                       c.budget_kopecks, c.spent_kopecks, greatest(0, c.budget_kopecks - c.spent_kopecks) as remaining,
                       c.created_at <= :weekAgo and r.campaign_id is null as idle
                from campaign c left join recent r on r.campaign_id = c.id
                where c.status <> 'DRAFT'
            )
            select count(*) filter (where active) as active, count(*) filter (where status = 'PAUSED') as paused,
                   count(*) filter (where status = 'COMPLETED') as completed,
                   count(distinct customer_id) filter (where active) as active_customers,
                   coalesce(sum(budget_kopecks) filter (where active), 0) as budget,
                   coalesce(sum(spent_kopecks) filter (where active), 0) as spent,
                   coalesce(sum(remaining) filter (where active), 0) as remaining,
                   count(*) filter (where active and budget_kopecks > 0 and remaining <= budget_kopecks / 10) as low,
                   count(*) filter (where active and idle) as idle,
                   count(*) filter (where handed_off) as handed_off
            from offers
            """.formatted(SUBMISSIONS);

    public Funds funds(Instant to) {
        var params = Map.of("until", Timestamp.from(to), "weekAgo", Timestamp.from(to.minus(Duration.ofDays(7))));
        return db.queryForObject(FUNDS, params, (rs, row) -> new Funds(
                rs.getLong("active"), rs.getLong("paused"), rs.getLong("completed"), rs.getLong("active_customers"),
                rs.getLong("budget"), rs.getLong("spent"), rs.getLong("remaining"), rs.getLong("low"),
                rs.getLong("idle"), rs.getLong("handed_off")));
    }
}
