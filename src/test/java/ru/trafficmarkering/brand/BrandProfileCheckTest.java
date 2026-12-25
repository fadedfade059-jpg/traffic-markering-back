package ru.trafficmarkering.brand;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsClient;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BrandProfileCheckTest {
    private final UUID task = UUID.randomUUID();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ScrapeCreatorsClient client = mock(ScrapeCreatorsClient.class);
    private final BrandProfileCheck check = new BrandProfileCheck(db, client);
    private final Instant start = Instant.parse("2026-01-01T10:00:00Z");

    private Map<String,Object> slot(String platform) {
        return Map.of("created_at", Timestamp.from(start), "expires_at", Timestamp.from(start.plusSeconds(86400)),
                "platform", platform, "external_id", "123", "username", "test");
    }

    @BeforeEach
    void setup() {
        when(client.isConfigured()).thenReturn(true);
        when(db.queryForList(anyString(), eq(task))).thenReturn(List.of(slot("YOUTUBE_SHORTS")));
        when(db.queryForList(anyString(), eq(String.class), eq(task))).thenReturn(List.of("YOUTUBE_SHORTS:known"));
    }

    @Test
    void checksEveryEmptySlotAndIgnoresOnlyConfirmedOtherPosts() {
        when(db.queryForList(anyString(), eq(task))).thenReturn(
                List.of(slot("YOUTUBE_SHORTS"), slot("TIKTOK"), slot("INSTAGRAM")));
        when(client.get(eq("/v1/youtube/channel/shorts"), anyMap())).thenReturn(Map.of("success", true,
                "shorts", List.of(Map.of("id", "known", "publishDate", start.toString()),
                        Map.of("id", "old", "publishDate", start.minusSeconds(1).toString()))));
        when(client.get(eq("/v1/tiktok/profile"), anyMap())).thenReturn(Map.of("success", true,
                "user", Map.of("id", "123", "privateAccount", false), "stats", Map.of("videoCount", 0)));
        when(client.get(eq("/v1/instagram/profile"), anyMap())).thenReturn(Map.of("success", true,
                "data", Map.of("user", Map.of("id", "123", "is_private", false, "has_clips", false,
                        "edge_owner_to_timeline_media", Map.of("count", 0, "edges", List.of(),
                                "page_info", Map.of("has_next_page", false))))));
        assertTrue(check.confirmedAbsent(task));
        when(client.get(eq("/v1/instagram/profile"), anyMap())).thenThrow(new IllegalStateException("offline"));
        assertFalse(check.confirmedAbsent(task));
    }

    @Test
    void incompleteOrUnknownSourcesMustNotPenalizeCreator() {
        when(client.get(anyString(), anyMap()))
                .thenReturn(Map.of("success", true, "shorts", List.of(Map.of("id", "unknown",
                        "publishDate", start.plusSeconds(86399).toString()))))
                .thenReturn(Map.of("success", true, "shorts", List.of(Map.of("id", "unknown"))))
                .thenReturn(Map.of("success", true, "shorts", List.of(), "continuationToken", "more"));
        assertFalse(check.confirmedAbsent(task));
        assertFalse(check.confirmedAbsent(task));
        assertFalse(check.confirmedAbsent(task));
        when(client.isConfigured()).thenReturn(false);
        assertFalse(check.confirmedAbsent(task));
    }

    @Test
    void verifiesTikTokFeedAgainstProfileCount() {
        when(db.queryForList(anyString(), eq(task))).thenReturn(List.of(slot("TIKTOK")));
        when(client.get(eq("/v1/tiktok/profile"), anyMap())).thenReturn(Map.of("success", true,
                "user", Map.of("id", "123", "privateAccount", false), "stats", Map.of("videoCount", 1)));
        when(client.get(eq("/v3/tiktok/profile/videos"), anyMap()))
                .thenReturn(Map.of("success", true, "has_more", 0, "aweme_list", List.of()))
                .thenReturn(Map.of("success", true, "has_more", 0, "aweme_list", List.of(
                        Map.of("author", Map.of("uid", "123"), "aweme_id", "321",
                                "create_time", start.minusSeconds(1000).getEpochSecond()))));
        assertFalse(check.confirmedAbsent(task));
        assertTrue(check.confirmedAbsent(task));
    }
}
