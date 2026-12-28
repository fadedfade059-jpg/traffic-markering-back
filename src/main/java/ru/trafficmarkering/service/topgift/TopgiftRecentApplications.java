package ru.trafficmarkering.service.topgift;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** До начала приёма запросов индексируем только ещё актуальные подачи подключённых офферов. */
@Component
@DependsOnDatabaseInitialization
@RequiredArgsConstructor
@Log4j2
class TopgiftRecentApplications {
    private final NamedParameterJdbcTemplate jdbc;
    private final TopgiftSettings settings;
    private final TopgiftRegistry registry;

    @PostConstruct
    void importRecent() {
        if (settings.campaigns().isEmpty()) return;
        // Для старых заявок без даты публикации дата подачи даёт верхнюю границу возраста.
        var candidates = jdbc.query("""
                SELECT id, campaign_id, video_url, coalesce(video_published_at, submitted_at, created_at) AS published
                FROM application a
                WHERE campaign_id IN (:ids) AND status <> 'IN_PROGRESS' AND video_url IS NOT NULL
                  AND coalesce(video_published_at, submitted_at, created_at) >= :since
                  AND NOT EXISTS (SELECT 1 FROM topgift_claim c WHERE c.source = 'OFFER' AND c.request_id = a.id::text)
                ORDER BY created_at, id
                """, Map.of("ids", settings.campaigns(), "since", Timestamp.from(Instant.now().minus(TopgiftRegistry.WINDOW))),
                (rs, i) -> new Candidate(rs.getObject("id", UUID.class), rs.getObject("campaign_id", UUID.class),
                        rs.getString("video_url"), rs.getTimestamp("published").toInstant()));
        int conflicts = 0, invalid = 0;
        for (Candidate video : candidates) {
            try {
                registry.claim(video.campaign, video.id, video.url, video.published);
            } catch (ResponseStatusException e) {
                if (e.getStatusCode() == HttpStatus.CONFLICT) conflicts++;
                else if (e.getStatusCode() == HttpStatus.BAD_REQUEST) invalid++;
                else throw e;
            }
        }
        log.info("TopGift: подач за последние 7 суток для переноса {}, дублей {}, без ключа или даты {}",
                candidates.size(), conflicts, invalid);
    }

    private record Candidate(UUID id, UUID campaign, String url, Instant published) {}
}
