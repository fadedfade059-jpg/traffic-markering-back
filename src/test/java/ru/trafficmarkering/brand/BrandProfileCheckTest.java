package ru.trafficmarkering.brand;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsClient;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BrandProfileCheckTest {
    private final UUID task = UUID.randomUUID();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ScrapeCreatorsClient client = mock(ScrapeCreatorsClient.class);
    private final BrandScrapeQuota quota = new BrandScrapeQuota(db,
            mock(org.springframework.transaction.PlatformTransactionManager.class));
    private final BrandProfileCheck check = new BrandProfileCheck(db, client, quota);
    private final Instant start = Instant.parse("2026-01-01T10:00:00Z");

    private Map<String,Object> slot(String platform) {
        return Map.of("created_at", Timestamp.from(start), "expires_at", Timestamp.from(start.plusSeconds(86400)),
                "platform", platform, "external_id", "123", "username", "test");
    }

    @BeforeEach
    void setup() {
        when(client.isConfigured()).thenReturn(true);
        when(db.queryForObject(contains("brand_scrape_pause"), eq(Boolean.class))).thenReturn(false);
        when(db.queryForList(anyString(), eq(task))).thenReturn(List.of(slot("YOUTUBE_SHORTS")));
        when(db.queryForList(anyString(), eq(String.class), eq(task))).thenReturn(List.of("YOUTUBE_SHORTS:known"));
    }

    @Test
    void checksEveryEmptySlotAndIgnoresOnlyConfirmedOtherPosts() {
        when(db.queryForList(anyString(), eq(task))).thenReturn(
                List.of(slot("YOUTUBE_SHORTS"), slot("TIKTOK"), slot("INSTAGRAM")));
        when(client.get(eq("/v1/youtube/channel/shorts"), anyMap())).thenReturn(Map.of("success", true,
                "channelId", "123", "shorts", List.of(
                        Map.of("id", "known", "channelId", "123", "publishDate", start.toString()),
                        Map.of("id", "old", "channel", Map.of("id","123"), "publishDate", start.minusSeconds(1).toString()))));
        when(client.get("/v1/youtube/channel", Map.of("channelId","123")))
                .thenReturn(Map.of("success",true,"channelId","123","shortsCount",2));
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
        when(client.get("/v1/youtube/channel", Map.of("channelId","123")))
                .thenReturn(Map.of("success",true,"channelId","123","shortsCount",1));
        when(client.get(eq("/v1/youtube/channel/shorts"), anyMap()))
                .thenReturn(Map.of("success", true,"channelId","123","shorts", List.of(Map.of("id", "unknown",
                        "channelId","123","publishDate", start.plusSeconds(86399).toString()))))
                .thenReturn(Map.of("success", true,"channelId","123","shorts", List.of(Map.of("id", "unknown","channelId","123"))))
                .thenReturn(Map.of("success", true,"channelId","123","shorts", List.of(), "continuationToken", "more"));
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

    private boolean absent(List<?> shorts,Map<String,Object> feed,Map<String,Object> channel) {
        var response = new java.util.HashMap<>(feed);
        response.put("success",true);
        response.put("shorts",shorts);
        when(client.get("/v1/youtube/channel/shorts",Map.of("channelId","123","sort","newest"))).thenReturn(response);
        when(client.get("/v1/youtube/channel",Map.of("channelId","123"))).thenReturn(channel);
        return check.confirmedAbsent(task);
    }

    @Test
    void singleOldShortStillRequiresMatchingOwnerOnItemFeedAndChannel() {
        var old = new java.util.HashMap<String,Object>();
        old.put("id","old");
        old.put("publishDate",start.minusSeconds(1).toString());
        var channel = Map.<String,Object>of("success",true,"channelId","123","shortsCount",1);
        var feed = Map.<String,Object>of("channelId","123");
        assertFalse(absent(List.of(old),feed,channel));
        old.put("channelId","other");
        assertFalse(absent(List.of(old),feed,channel));
        old.put("channelId","123");
        assertFalse(absent(List.of(old),Map.of(),channel));
        assertFalse(absent(List.of(old),Map.of("channelId","other"),channel));
        assertFalse(absent(List.of(old),feed,Map.of("success",true,"channelId","other","shortsCount",1)));
        assertTrue(absent(List.of(old),feed,channel));
        old.put("ownerByline",Map.of("channelId","other"));
        assertFalse(absent(List.of(old),feed,channel));
        old.remove("channelId");
        old.remove("ownerByline");
        old.put("owner",Map.of("channelId","123"));
        assertTrue(absent(List.of(old),feed,channel));
        old.put("owner",Map.of("channelId","other"));
        assertFalse(absent(List.of(old),feed,channel));
        old.remove("owner");
        old.put("ownerByline",Map.of("channelId","123"));
        assertTrue(absent(List.of(old),feed,Map.of("success",true,"channelId","123","videoCount",1)));
    }

    @Test
    void truncatedOrAmbiguousShortsHistoryCannotClearReservation() {
        var old = Map.of("id","old","channelId","123","publishDate",start.minusSeconds(1).toString());
        var feed = Map.<String,Object>of("channelId","123");
        var channel = Map.<String,Object>of("success",true,"channelId","123","shortsCount",1);
        assertFalse(absent(List.of(old),feed,Map.of("success",true,"channelId","123")));
        for (Object incomplete:List.of(0,2,1.3,"1K",-1))
            assertFalse(absent(List.of(old),feed,Map.of("success",true,"channelId","123","shortsCount",incomplete)));
        assertFalse(absent(List.of(old,old),feed,Map.of("success",true,"channelId","123","shortsCount",2)));
        for (var marker:List.of("continuationToken","continuation","nextPageToken","hasMore","hasNextPage","isPrivate"))
            assertFalse(absent(List.of(old),Map.of("channelId","123",marker,true),channel));
        assertFalse(absent(List.of(old),Map.of("channelId","123","owner",Map.of("id","other")),channel));
        assertFalse(absent(List.of(old),feed,Map.of("success",true,"channelId","123","shortsCount",1,"videoCount",0)));
        assertFalse(absent(List.of(old),Map.of("channelId","123","complete",false),channel));
        assertFalse(absent(List.of(old),Map.of("channelId","123","totalCount",2),channel));
        assertFalse(absent(List.of(),feed,Map.of("success",true,"channelId","123")));
        assertFalse(absent(List.of(),feed,channel));
        assertTrue(absent(List.of(),feed,Map.of("success",true,"channelId","123","shortsCount",0)));
    }

    private record Feed(String platform, String first, String profile, String second, String details,
                        String incomplete) {
        @Override public String toString() { return platform; }
    }

    private static List<Feed> feeds() {
        return List.of(
                new Feed("TIKTOK", "/v1/tiktok/profile", """
                        {"success":true,"user":{"id":"123","privateAccount":false},"stats":{"videoCount":1}}
                        """, "/v3/tiktok/profile/videos", """
                        {"success":true,"has_more":0,"aweme_list":[
                          {"aweme_id":"old","author":{"uid":"123"},"create_time":1735689600}]}
                        """, """
                        {"success":true,"has_more":1,"aweme_list":[]}
                        """),
                new Feed("INSTAGRAM", "/v1/instagram/profile", """
                        {"success":true,"data":{"user":{"id":"123","is_private":false,"has_clips":true,
                          "edge_owner_to_timeline_media":{"count":0,"edges":[],"page_info":{"has_next_page":false}}}}}
                        """, "/v1/instagram/user/reels", """
                        {"success":true,"paging_info":{"more_available":false},"items":[
                          {"media":{"code":"old","taken_at":1735689600}}]}
                        """, """
                        {"success":true,"paging_info":{"more_available":true},"items":[]}
                        """),
                new Feed("YOUTUBE_SHORTS", "/v1/youtube/channel/shorts", """
                        {"success":true,"channelId":"123","shorts":[]}
                        """, "/v1/youtube/channel", """
                        {"success":true,"channelId":"123","shortsCount":0}
                        """, """
                        {"success":true,"channelId":"123","shorts":[],"continuationToken":"more"}
                        """));
    }

    private static Stream<Arguments> refusals() {
        return feeds().stream().flatMap(feed -> Stream.of(402, 400).flatMap(code ->
                Stream.of(Arguments.of(feed, feed.first(), code), Arguments.of(feed, feed.second(), code))));
    }

    private static void expect(MockRestServiceServer server, String path, int code, String body) {
        // Exactly one request, in order. A retry or a query to a later slot fails the test.
        server.expect(request -> assertEquals(path, request.getURI().getPath()))
                .andRespond(withStatus(HttpStatus.valueOf(code)).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    @ParameterizedTest(name = "{0} {1} HTTP {2}")
    @MethodSource("refusals")
    void sourceRefusalStopsInspectionUntilExplicitRecovery(Feed feed, String failingPath, int code) {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var source = new ScrapeCreatorsClient("https://fixture.invalid", "fixture");
        ReflectionTestUtils.setField(source, "restClient", builder.build());
        var inspection = new BrandProfileCheck(db, source, quota);
        String next = feed.platform().equals("TIKTOK") ? "INSTAGRAM" : "TIKTOK";
        when(db.queryForList(anyString(), eq(task))).thenReturn(List.of(slot(feed.platform()), slot(next)));
        if (failingPath.equals(feed.second())) expect(server, feed.first(), 200, feed.profile());
        expect(server, failingPath, code, "fixture refusal");
        assertFalse(inspection.confirmedAbsent(task));
        server.verify();

        verify(db, times(code == 402 ? 1 : 0)).update(contains("insert into brand_scrape_pause"), any(UUID.class));
        if (code == 402) {
            when(db.queryForObject(contains("brand_scrape_pause"), eq(Boolean.class))).thenReturn(true);
            assertFalse(inspection.confirmedAbsent(task));
            server.verify();
            when(db.queryForObject(contains("brand_scrape_pause"), eq(Boolean.class))).thenReturn(false);
        }
        // Separate, explicit inspection after the simulated source issue was resolved.
        server.reset();
        when(db.queryForList(anyString(), eq(task))).thenReturn(List.of(slot(feed.platform())));
        expect(server, feed.first(), 200, feed.profile());
        expect(server, feed.second(), 200, feed.details());
        assertTrue(inspection.confirmedAbsent(task));
        server.verify();
    }

    @ParameterizedTest(name = "{0} incomplete page")
    @MethodSource("feeds")
    void incompleteHistoryRemainsUnknownWithoutFollowingPagination(Feed feed) {
        when(db.queryForList(anyString(), eq(task))).thenReturn(List.of(slot(feed.platform())));
        boolean shorts = feed.platform().equals("YOUTUBE_SHORTS");
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var source = new ScrapeCreatorsClient("https://fixture.invalid", "fixture");
        ReflectionTestUtils.setField(source, "restClient", builder.build());
        if (!shorts) expect(server, feed.first(), 200, feed.profile());
        expect(server, shorts ? feed.first() : feed.second(), 200, feed.incomplete());
        assertFalse(new BrandProfileCheck(db, source, quota).confirmedAbsent(task));
        server.verify();
    }
}
