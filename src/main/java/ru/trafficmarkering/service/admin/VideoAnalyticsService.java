package ru.trafficmarkering.service.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.CampaignRow;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.PlatformRow;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.VideoMetrics;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.VideoPoint;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.repository.SeriesStep;
import ru.trafficmarkering.repository.VideoAnalyticsRepository;
import ru.trafficmarkering.repository.VideoAnalyticsRepository.Accounts;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.social.SocialIntegration;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class VideoAnalyticsService {

    private static final int MAX_POINTS = 400;

    private final VideoAnalyticsRepository repository;
    private final SocialIntegration integration;
    private final CurrentUserService currentUser;

    public VideoAnalyticsDTO dashboard(Integer days, SeriesStep step, String tz) {
        currentUser.require(Role.ADMIN);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ZoneId zone;
        try {
            zone = ZoneId.of(tz.trim());
        } catch (DateTimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неизвестный часовой пояс");
        }
        return report(AnalyticsPeriod.start(days, now), now, step, zone);
    }

    /** Для планировщика сводки. Границы передаются явно, чтобы не считать неполные сегодняшние сутки. */
    public VideoAnalyticsDTO summary(Instant from, Instant to, ZoneId zone) {
        return report(from, to, SeriesStep.DAY, zone);
    }

    private VideoAnalyticsDTO report(Instant from, Instant to, SeriesStep step, ZoneId zone) {
        Instant first = from == null ? repository.firstSubmission().orElse(to) : from;
        List<Instant> starts = bucketStarts(first, to, step, zone);
        var videos = repository.videos(starts, to);
        var accounts = repository.accounts(from, to, integration.linkMethod());
        List<PlatformRow> platforms = new ArrayList<>();
        for (Platform platform : Platform.values()) {
            if (Platform.acceptingVideos().contains(platform) || videos.platforms().containsKey(platform)) {
                Accounts links = accounts.platforms().getOrDefault(platform, Accounts.ZERO);
                platforms.add(new PlatformRow(platform, links.active(), links.added(), links.owners(),
                        videos.platforms().getOrDefault(platform, VideoMetrics.ZERO)));
            }
        }
        List<CampaignRow> campaigns = repository.campaigns(videos.campaigns()).stream()
                .filter(row -> row.status() != CampaignStatus.DRAFT || row.metrics().submitted() > 0)
                .sorted(Comparator.comparingLong((CampaignRow row) -> row.metrics().submitted()).reversed()
                        .thenComparing(CampaignRow::title).thenComparing(CampaignRow::campaignId))
                .toList();
        long active = campaigns.stream().filter(row -> row.status() == CampaignStatus.ACTIVE).count();
        List<VideoPoint> points = new ArrayList<>();
        for (int i = 0; i < starts.size() && starts.get(i).isBefore(to); i++) {
            Instant end = i + 1 == starts.size() ? to : starts.get(i + 1);
            points.add(new VideoPoint(starts.get(i).toString(), end.toString(),
                    videos.buckets().getOrDefault(i + 1, VideoMetrics.ZERO)));
        }
        return new VideoAnalyticsDTO(from == null ? null : from.toString(), to.toString(), zone.getId(), step,
                accounts.total().active(), accounts.total().added(), accounts.total().owners(), active,
                videos.total(), platforms, campaigns, points);
    }

    /** Первый и последний интервалы ограничены выбранным периодом. Полночь зависит от календаря зоны. */
    private static List<Instant> bucketStarts(Instant from, Instant to, SeriesStep step, ZoneId zone) {
        List<Instant> starts = new ArrayList<>();
        starts.add(from);
        LocalDate date = from.atZone(zone).toLocalDate();
        while (true) {
            date = switch (step) {
                case DAY -> date.plusDays(1);
                case WEEK -> date.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
                case MONTH -> date.with(TemporalAdjusters.firstDayOfNextMonth());
            };
            Instant next = date.atStartOfDay(zone).toInstant();
            if (!next.isBefore(to)) {
                return starts;
            }
            if (starts.size() >= MAX_POINTS) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "За этот период выберите шаг крупнее");
            }
            if (next.isAfter(starts.get(starts.size() - 1))) {
                starts.add(next);
            }
        }
    }
}
