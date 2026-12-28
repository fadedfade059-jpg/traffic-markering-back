package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.CampaignRow;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.VideoMetrics;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.social.SocialLinkMethod;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class VideoAnalyticsRepository {

    // У старых обычных откликов время подачи отдельно не хранилось. Как в очереди модерации,
    // используем created_at только при отсутствии submitted_at. Пробный расчёт ещё не подача.
    private static final String SUBMISSIONS = """
            select campaign_id, platform, creator_id, status, views, accrued_kopecks, payout_reduction_percent,
                   coalesce(submitted_at, created_at) as sent_at
            from application
            where status <> 'IN_PROGRESS' and video_url is not null
            """;

    // Один проход по роликам. Уникальные авторы считаются заново в каждом разрезе.
    // width_bucket нумерует интервалы от 1, граница относится к следующему интервалу.
    private static final String VIDEOS = """
            with submitted as (%s), videos as (
                select *, width_bucket(sent_at, cast(array[ :starts ] as timestamptz[])) as bucket,
                       status in ('APPROVED', 'COMPLETED') as accepted
                from submitted where sent_at >= :since and sent_at < :until
            )
            select campaign_id, platform, bucket, count(*) as submitted, count(distinct creator_id) as creators,
                   count(*) filter (where status = 'PENDING') as pending,
                   count(*) filter (where accepted) as approved,
                   count(*) filter (where accepted and payout_reduction_percent > 0) as reduced,
                   count(*) filter (where status = 'REJECTED') as rejected,
                   coalesce(sum(views), 0) as views,
                   coalesce(sum(views) filter (where accepted), 0) as approved_views,
                   coalesce(sum(accrued_kopecks) filter (where accepted), 0) as accrued
            from videos group by grouping sets ((), (campaign_id), (platform), (bucket))
            """.formatted(SUBMISSIONS);

    private static final String ACCOUNTS = """
            select platform, count(*) as active, count(distinct user_id) as owners,
                   count(*) filter (where connected_at >= :since and connected_at < :until) as added
            from social_account where status = 'ACTIVE' and link_method = :method
            group by grouping sets ((), (platform))
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public Optional<Instant> firstSubmission() {
        return Optional.ofNullable(jdbc.queryForObject("select min(sent_at) from (" + SUBMISSIONS + ") s",
                Map.of(), Timestamp.class)).map(Timestamp::toInstant);
    }

    public record Accounts(long active, long added, long owners) {
        public static final Accounts ZERO = new Accounts(0, 0, 0);
    }

    public record AccountStats(Accounts total, Map<Platform, Accounts> platforms) {
    }

    public AccountStats accounts(Instant from, Instant to, SocialLinkMethod method) {
        Map<Platform, Accounts> platforms = new EnumMap<>(Platform.class);
        Map<String, Object> parameters = Map.of("since", Timestamp.from(from == null ? Instant.EPOCH : from),
                "until", Timestamp.from(to), "method", method.name());
        return jdbc.query(ACCOUNTS, parameters, rs -> {
            Accounts total = Accounts.ZERO;
            while (rs.next()) {
                Accounts accounts = new Accounts(rs.getLong("active"), rs.getLong("added"), rs.getLong("owners"));
                String platform = rs.getString("platform");
                if (platform == null) {
                    total = accounts;
                } else {
                    platforms.put(Platform.valueOf(platform), accounts);
                }
            }
            return new AccountStats(total, platforms);
        });
    }

    public record VideoStats(VideoMetrics total, Map<Platform, VideoMetrics> platforms,
                             Map<UUID, VideoMetrics> campaigns, Map<Integer, VideoMetrics> buckets) {
    }

    public VideoStats videos(List<Instant> starts, Instant to) {
        Map<String, Object> parameters = Map.of("since", Timestamp.from(starts.get(0)), "until", Timestamp.from(to),
                "starts", starts.stream().map(Timestamp::from).toList());
        return jdbc.query(VIDEOS, parameters, rs -> {
            VideoMetrics total = VideoMetrics.ZERO;
            Map<Platform, VideoMetrics> platforms = new EnumMap<>(Platform.class);
            Map<UUID, VideoMetrics> campaigns = new HashMap<>();
            Map<Integer, VideoMetrics> buckets = new HashMap<>();
            while (rs.next()) {
                VideoMetrics metrics = new VideoMetrics(rs.getLong("submitted"), rs.getLong("creators"),
                        rs.getLong("pending"), rs.getLong("approved"), rs.getLong("reduced"), rs.getLong("rejected"),
                        rs.getLong("views"), rs.getLong("approved_views"), rs.getLong("accrued"));
                UUID campaignId = rs.getObject("campaign_id", UUID.class);
                String platform = rs.getString("platform");
                Integer bucket = rs.getObject("bucket", Integer.class);
                if (campaignId != null) {
                    campaigns.put(campaignId, metrics);
                } else if (platform != null) {
                    platforms.put(Platform.valueOf(platform), metrics);
                } else if (bucket != null) {
                    buckets.put(bucket, metrics);
                } else {
                    total = metrics;
                }
            }
            return new VideoStats(total, platforms, campaigns, buckets);
        });
    }

    public List<CampaignRow> campaigns(Map<UUID, VideoMetrics> metrics) {
        return jdbc.query("select id, coalesce(nullif(trim(title), ''), 'Без названия') as title, status from campaign",
                (rs, row) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    return new CampaignRow(id, rs.getString("title"), CampaignStatus.valueOf(rs.getString("status")),
                            metrics.getOrDefault(id, VideoMetrics.ZERO));
                });
    }
}
