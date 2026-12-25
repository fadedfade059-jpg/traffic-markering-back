package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsClient;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static ru.trafficmarkering.service.http.JsonNode.*;

/** Неполный ответ, закрытый профиль и недоступность площадки требуют разбора.
 * Проверяем только слоты без подтверждённых ссылок. */
@Component
@RequiredArgsConstructor
public class BrandProfileCheck {
    private final JdbcTemplate db;
    private final ScrapeCreatorsClient client;

    public boolean confirmedAbsent(UUID taskId) {
        if (taskId == null || !client.isConfigured()) return false;
        try {
            var slots = db.queryForList("""
                    SELECT t.created_at,t.expires_at,s.platform,p.external_id,p.username
                    FROM brand_task t JOIN brand_slot s ON s.task_id=t.id
                    JOIN brand_profile p ON p.id=s.profile_id
                    WHERE t.id=? AND t.expires_at<=clock_timestamp()
                      AND NOT EXISTS (SELECT 1 FROM brand_post b WHERE b.task_id=t.id AND b.platform=s.platform)
                    """, taskId);
            if (slots.isEmpty()) return false;
            Set<String> known = new HashSet<>(db.queryForList("""
                    SELECT b.video_key FROM brand_slot s JOIN brand_slot other ON other.profile_id=s.profile_id
                    JOIN brand_post b ON b.task_id=other.task_id AND b.platform=other.platform
                    JOIN brand_task t ON t.id=s.task_id WHERE s.task_id=? AND other.task_id<>s.task_id
                      AND b.published_at>=date_trunc('second',t.created_at) AND b.published_at<=t.expires_at
                    """, String.class, taskId));
            for (var slot : slots) {
                var check = new Window(((Timestamp)slot.get("created_at")).toInstant().truncatedTo(ChronoUnit.SECONDS),
                        ((Timestamp)slot.get("expires_at")).toInstant(), known);
                String id = text(slot, "external_id"), handle = text(slot, "username");
                if (id == null || handle == null) return false;
                boolean clear = switch (text(slot, "platform")) {
                    case "TIKTOK" -> tiktok(id, handle, check);
                    case "INSTAGRAM" -> instagram(id, handle, check);
                    case "YOUTUBE_SHORTS" -> shorts(id, check);
                    default -> false;
                };
                if (!clear) return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private record Window(Instant from, Instant until, Set<String> known) {
        boolean unrelated(String key, Instant at) {
            return at.isBefore(from) || !at.isBefore(until) || known.contains(key);
        }

        boolean unrelated(String key, Long seconds) {
            return seconds != null && seconds > 0 && seconds < 100_000_000_000L
                    && unrelated(key, Instant.ofEpochSecond(seconds));
        }
    }

    private Map<String,Object> get(String path, Map<String,String> params) {
        var response = client.get(path, params);
        if (!Boolean.TRUE.equals(response.get("success"))) throw new IllegalStateException("Нет подтверждения");
        return response;
    }

    // Список TikTok иногда пропускает публикации. Сверяем все уникальные id со счётчиком профиля.
    private boolean tiktok(String id, String handle, Window window) {
        var profile = get("/v1/tiktok/profile", Map.of("user_id", id));
        var user = object(profile, "user");
        Long count = number(object(profile, "stats"), "videoCount");
        if (!id.equals(text(user, "id")) || !Boolean.FALSE.equals(user.get("privateAccount"))
                || count == null || count < 0) return false;
        if (count == 0) return true;
        var response = get("/v3/tiktok/profile/videos", Map.of("handle", handle, "user_id", id));
        if (!Long.valueOf(0).equals(number(response, "has_more"))) return false;
        Set<String> ids = new HashSet<>();
        for (Object value : array(response, "aweme_list")) {
            var post = firstObject(List.of(value));
            String key = text(post, "aweme_id");
            if (!id.equals(text(object(post,"author"),"uid")) || key == null
                    || !window.unrelated("TIKTOK:" + key, number(post, "create_time"))) return false;
            ids.add(key);
        }
        return count == ids.size();
    }

    // Лента Reels пропускает закреплённые публикации, поэтому отдельно сверяем сетку профиля.
    private boolean instagram(String id, String handle, Window window) {
        var response = get("/v1/instagram/profile", Map.of("handle", handle));
        var user = object(object(response, "data"), "user");
        var feed = object(user, "edge_owner_to_timeline_media");
        if (!id.equals(text(user, "id")) || !Boolean.FALSE.equals(user.get("is_private"))
                || !Boolean.FALSE.equals(object(feed, "page_info").get("has_next_page"))
                || !(feed.get("edges") instanceof List<?> edges)
                || !Long.valueOf(edges.size()).equals(number(feed, "count"))) return false;
        for (Object value : edges) {
            var post = object(firstObject(List.of(value)), "node");
            if ("GraphImage".equals(text(post, "__typename"))) continue;
            String code = text(post, "shortcode");
            if (code == null || !window.unrelated("INSTAGRAM:instagram.com/reel/" + code,
                    number(post, "taken_at_timestamp"))) return false;
        }
        if (Boolean.FALSE.equals(user.get("has_clips"))) return true;
        var reels = get("/v1/instagram/user/reels", Map.of("user_id", id));
        if (!Boolean.FALSE.equals(object(reels, "paging_info").get("more_available"))
                || array(reels, "items").isEmpty()) return false;
        for (Object value : array(reels, "items")) {
            var reel = object(firstObject(List.of(value)), "media");
            String code = text(reel, "code");
            if (code == null || !window.unrelated("INSTAGRAM:instagram.com/reel/" + code,
                    number(reel, "taken_at"))) return false;
        }
        return true;
    }

    private boolean shorts(String id, Window window) {
        var response = get("/v1/youtube/channel/shorts", Map.of("channelId", id, "sort", "newest"));
        if (!(response.get("shorts") instanceof List<?> videos)
                || text(response, "continuationToken") != null) return false;
        if (videos.isEmpty()) {
            return id.equals(text(get("/v1/youtube/channel", Map.of("channelId", id)), "channelId"));
        }
        for (Object value : videos) {
            var video = firstObject(List.of(value));
            String key = text(video, "id"), date = text(video, "publishDate");
            if (key == null || date == null || !window.unrelated("YOUTUBE_SHORTS:" + key, Instant.parse(date))) {
                return false;
            }
        }
        return true;
    }
}
