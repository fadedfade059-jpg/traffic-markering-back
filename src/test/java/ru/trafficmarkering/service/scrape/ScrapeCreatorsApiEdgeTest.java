package ru.trafficmarkering.service.scrape;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.application.Platform;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Краевые случаи разбора ответов ScrapeCreators: пустые ответы, запасные поля, необычные форматы. */
class ScrapeCreatorsApiEdgeTest {

    private final ScrapeCreatorsClient client = mock(ScrapeCreatorsClient.class);
    private final ScrapeCreatorsApi api = new ScrapeCreatorsApi(client);

    private static void assertNotFound(Runnable call, String message) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ScrapeCreatorsException.class, e -> {
            assertThat(e.notFound()).isTrue();
            assertThat(e.getMessage()).isEqualTo(message);
        });
    }

    @Test
    @DisplayName("Настроенность берётся у клиента")
    void configuredDelegates() {
        when(client.isConfigured()).thenReturn(true);
        assertThat(api.isConfigured()).isTrue();
    }

    @Test
    @DisplayName("Telegram ScrapeCreators не поддерживает — ошибка без запроса")
    void telegramUnsupported() {
        ProfileRef ref = new ProfileRef(ProfileRef.Kind.HANDLE, "chan");
        assertThatThrownBy(() -> api.profile(Platform.TELEGRAM, ref))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TELEGRAM");
        assertThatThrownBy(() -> api.video(Platform.TELEGRAM, "https://t.me/c/1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(api.videoFileUrl(Platform.YOUTUBE_SHORTS, "https://youtu.be/x")).isEmpty();
        verify(client, never()).get(anyString(), anyMap());
    }

    @Test
    @DisplayName("Файл ролика TikTok: первая http-ссылка по порядку play_addr → download_addr")
    void tiktokFileUrl() {
        when(client.get("/v2/tiktok/video", Map.of("url", "u1"))).thenReturn(Map.of("aweme_detail", Map.of("video", Map.of(
                "play_addr", Map.of("url_list", List.of("rtmp://bad", 5)),
                "download_addr", Map.of("url_list", List.of("https://cdn/dl.mp4"))))));
        when(client.get("/v2/tiktok/video", Map.of("url", "u2"))).thenReturn(Map.of("aweme_detail", Map.of()));

        assertThat(api.videoFileUrl(Platform.TIKTOK, "u1")).contains("https://cdn/dl.mp4");
        assertThat(api.videoFileUrl(Platform.TIKTOK, "u2")).isEmpty();
    }

    @Test
    @DisplayName("Файл ролика Instagram — video_url публикации")
    void instagramFileUrl() {
        when(client.get("/v1/instagram/post", Map.of("url", "p1"))).thenReturn(Map.of("data",
                Map.of("xdt_shortcode_media", Map.of("video_url", "https://cdn/v.mp4"))));
        when(client.get("/v1/instagram/post", Map.of("url", "p2"))).thenReturn(Map.of("data", Map.of()));

        assertThat(api.videoFileUrl(Platform.INSTAGRAM, "p1")).isEqualTo(Optional.of("https://cdn/v.mp4"));
        assertThat(api.videoFileUrl(Platform.INSTAGRAM, "p2")).isEmpty();
    }

    @Test
    @DisplayName("Пустые ответы по роликам и профилям — 404 с понятным текстом")
    void emptyResponsesAreNotFound() {
        when(client.get(anyString(), anyMap())).thenReturn(Map.of("success", true));

        assertNotFound(() -> api.video(Platform.TIKTOK, "u"), "TikTok не отдал ролик");
        assertNotFound(() -> api.video(Platform.INSTAGRAM, "u"), "Instagram не отдал публикацию");
        assertNotFound(() -> api.video(Platform.YOUTUBE_SHORTS, "u"), "YouTube не отдал ролик");
        assertNotFound(() -> api.profile(Platform.INSTAGRAM, new ProfileRef(ProfileRef.Kind.HANDLE, "a")),
                "Instagram не отдал профиль @a");
        assertNotFound(() -> api.profile(Platform.YOUTUBE_SHORTS, new ProfileRef(ProfileRef.Kind.URL,
                "https://www.youtube.com/c/x")), "YouTube не отдал канал https://www.youtube.com/c/x");
    }

    @Test
    @DisplayName("Instagram: нулевой video_play_count заменяется video_view_count, комментарии из любого edge")
    void instagramViewsFallback() {
        when(client.get("/v1/instagram/post", Map.of("url", "a"))).thenReturn(Map.of("data", Map.of("xdt_shortcode_media",
                Map.of("video_play_count", 0, "video_view_count", 1500,
                        "edge_liked_by", Map.of("count", 7),
                        "edge_media_preview_comment", Map.of("count", 3),
                        "owner", Map.of("id", "1", "username", "x")))));
        when(client.get("/v1/instagram/post", Map.of("url", "b"))).thenReturn(Map.of("data", Map.of("xdt_shortcode_media",
                Map.of("video_play_count", 0, "video_view_count", 0))));
        when(client.get("/v1/instagram/post", Map.of("url", "c"))).thenReturn(Map.of("data", Map.of("xdt_shortcode_media",
                Map.of("taken_at_timestamp", 0, "owner", Map.of()))));

        ScrapeVideo a = api.video(Platform.INSTAGRAM, "a");
        assertThat(a.views()).isEqualTo(1500L);
        assertThat(a.likes()).isEqualTo(7L);
        assertThat(a.comments()).isEqualTo(3L);
        assertThat(api.video(Platform.INSTAGRAM, "b").views()).isZero();
        ScrapeVideo c = api.video(Platform.INSTAGRAM, "c");
        assertThat(c.views()).isNull();
        assertThat(c.likes()).isNull();
        assertThat(c.comments()).isNull();
        assertThat(c.publishedAt()).isNull();
    }

    @Test
    @DisplayName("YouTube-канал по нику и по ссылке; ник из ссылки канала, иначе введённый")
    void youtubeChannelParams() {
        when(client.get("/v1/youtube/channel", Map.of("handle", "pat"))).thenReturn(Map.of(
                "channelId", "UC1", "channel", "https://www.youtube.com/channel/UC1", "links", List.of()));
        when(client.get("/v1/youtube/channel", Map.of("url", "https://www.youtube.com/c/pat"))).thenReturn(Map.of(
                "channelId", "UC2", "channel", "https://www.youtube.com/@/",
                "avatar", Map.of("image", Map.of("sources", List.of(
                        Map.of("url", "https://img/small"), Map.of("url", " "), "junk")))));

        ScrapeProfile byHandle = api.profile(Platform.YOUTUBE_SHORTS, new ProfileRef(ProfileRef.Kind.HANDLE, "pat"));
        assertThat(byHandle.username()).isEqualTo("pat");
        assertThat(byHandle.links()).isEmpty();
        assertThat(byHandle.privacy()).isEqualTo(ScrapeProfile.Privacy.PUBLIC);

        ScrapeProfile byUrl = api.profile(Platform.YOUTUBE_SHORTS,
                new ProfileRef(ProfileRef.Kind.URL, "https://www.youtube.com/c/pat"));
        assertThat(byUrl.username()).isNull();
        assertThat(byUrl.avatarUrl()).isEqualTo("https://img/small");
        assertThat(byUrl.linksKnown()).isFalse();
    }

    @Test
    @DisplayName("Ссылки канала YouTube: объекты с url/link/href; незнакомый формат — «не разобрали»")
    void youtubeLinksFormats() {
        when(client.get("/v1/youtube/channel", Map.of("channelId", "UCa"))).thenReturn(Map.of("channelId", "UCa",
                "links", List.of(Map.of("link", "https://a.ru"), Map.of("href", "https://b.ru"),
                        Map.of("title", "без ссылки"), "https://a.ru", 42)));
        when(client.get("/v1/youtube/channel", Map.of("channelId", "UCb"))).thenReturn(Map.of("channelId", "UCb",
                "links", List.of(Map.of("title", "x"), 1)));

        assertThat(api.profile(Platform.YOUTUBE_SHORTS, new ProfileRef(ProfileRef.Kind.CHANNEL_ID, "UCa")).links())
                .containsExactly("https://a.ru", "https://b.ru");
        assertThat(api.profile(Platform.YOUTUBE_SHORTS, new ProfileRef(ProfileRef.Kind.CHANNEL_ID, "UCb")).links())
                .isNull();
    }

    @Test
    @DisplayName("YouTube-ролик: канал из ownerByline, просмотры из текста, дата в разных форматах")
    void youtubeVideoFallbacks() {
        Map<String, Object> first = new HashMap<>();
        first.put("id", "v1");
        first.put("ownerByline", Map.of("channelId", "UCowner"));
        first.put("viewCountText", "1 234 567 просмотров");
        first.put("publishDate", "2025-06-18T02:45:25-07:00");
        when(client.get("/v1/youtube/video", Map.of("url", "v1"))).thenReturn(first);
        when(client.get("/v1/youtube/video", Map.of("url", "v2"))).thenReturn(Map.of("id", "v2",
                "viewCountText", "нет просмотров", "publishDate", "вчера"));
        when(client.get("/v1/youtube/video", Map.of("url", "v3"))).thenReturn(Map.of("id", "v3",
                "viewCountText", "99999999999999999999999"));
        when(client.get("/v1/youtube/video", Map.of("url", "v4"))).thenReturn(Map.of("id", "v4"));

        ScrapeVideo v1 = api.video(Platform.YOUTUBE_SHORTS, "v1");
        assertThat(v1.authorId()).isEqualTo("UCowner");
        assertThat(v1.views()).isEqualTo(1_234_567L);
        assertThat(v1.publishedAt()).isEqualTo(Instant.parse("2025-06-18T09:45:25Z"));

        ScrapeVideo v2 = api.video(Platform.YOUTUBE_SHORTS, "v2");
        assertThat(v2.views()).isNull();
        assertThat(v2.publishedAt()).isNull();
        assertThat(api.video(Platform.YOUTUBE_SHORTS, "v3").views()).isNull();
        ScrapeVideo v4 = api.video(Platform.YOUTUBE_SHORTS, "v4");
        assertThat(v4.views()).isNull();
        assertThat(v4.authorId()).isNull();
        assertThat(v4.authorLabel()).isEqualTo("неизвестного автора");
    }

    @Test
    @DisplayName("Закрытость профиля: строки и числа как флаги")
    void privacyFlagsAsStringsAndNumbers() {
        when(client.get("/v1/tiktok/profile", Map.of("handle", "s"))).thenReturn(Map.of(
                "user", Map.of("id", "1", "privateAccount", "false", "secret", 1)));
        when(client.get("/v1/tiktok/profile", Map.of("handle", "p"))).thenReturn(Map.of(
                "user", Map.of("id", "2", "privateAccount", 0, "secret", "false")));
        when(client.get("/v1/tiktok/profile", Map.of("handle", "t"))).thenReturn(Map.of(
                "user", Map.of("id", "3", "privateAccount", "true")));
        when(client.get("/v1/tiktok/profile", Map.of("handle", "u"))).thenReturn(Map.of(
                "user", Map.of("id", "4", "privateAccount", "maybe", "avatarThumb", "https://img/t")));

        assertThat(api.profile(Platform.TIKTOK, new ProfileRef(ProfileRef.Kind.HANDLE, "s")).privacy())
                .isEqualTo(ScrapeProfile.Privacy.PRIVATE);
        assertThat(api.profile(Platform.TIKTOK, new ProfileRef(ProfileRef.Kind.HANDLE, "p")).privacy())
                .isEqualTo(ScrapeProfile.Privacy.PUBLIC);
        assertThat(api.profile(Platform.TIKTOK, new ProfileRef(ProfileRef.Kind.HANDLE, "t")).privacy())
                .isEqualTo(ScrapeProfile.Privacy.PRIVATE);
        ScrapeProfile unknown = api.profile(Platform.TIKTOK, new ProfileRef(ProfileRef.Kind.HANDLE, "u"));
        assertThat(unknown.privacy()).isEqualTo(ScrapeProfile.Privacy.UNKNOWN);
        assertThat(unknown.avatarUrl()).isEqualTo("https://img/t");
    }

    @Test
    @DisplayName("Разбор ссылки профиля: пустое, битые адреса, чужие хосты и разделы")
    void profileRefEdgeCases() {
        assertThat(ProfileRef.parse(Platform.TIKTOK, null)).isEmpty();
        assertThat(ProfileRef.parse(null, "nick")).isEmpty();
        assertThat(ProfileRef.parse(Platform.TIKTOK, "   ")).isEmpty();
        assertThat(ProfileRef.parse(Platform.TIKTOK, "https://tiktok.com/@a b")).isEmpty();
        assertThat(ProfileRef.parse(Platform.TELEGRAM, "https://t.me/channel")).isEmpty();
        assertThat(ProfileRef.parse(Platform.TELEGRAM, "channel")).isEmpty();
        assertThat(ProfileRef.parse(Platform.YOUTUBE_SHORTS, "https://vimeo.com/@pat")).isEmpty();
        assertThat(ProfileRef.parse(Platform.YOUTUBE_SHORTS, "https://youtube.com/watch")).isEmpty();
        assertThat(ProfileRef.parse(Platform.YOUTUBE_SHORTS, "https://youtube.com/")).isEmpty();
        assertThat(ProfileRef.parse(Platform.YOUTUBE_SHORTS, "https://youtube.com/user/pat"))
                .contains(new ProfileRef(ProfileRef.Kind.URL, "https://www.youtube.com/user/pat"));
        assertThat(new ProfileRef(ProfileRef.Kind.CHANNEL_ID, "UC1").label()).isEqualTo("UC1");
    }

    @Test
    @DisplayName("Подпись автора ролика: ник, иначе id")
    void videoAuthorLabel() {
        assertThat(new ScrapeVideo("42", null, null, null, null, null, null, null).authorLabel()).isEqualTo("42");
        assertThat(new ScrapeVideo("42", "nick", null, null, null, null, null, null).authorLabel()).isEqualTo("@nick");
    }

    private Duration tiktokDuration(Object duration) {
        Map<String, Object> aweme = new HashMap<>(Map.of("aweme_id", "1"));
        if (duration != null) {
            aweme.put("video", Map.of("duration", duration));
        }
        when(client.get("/v2/tiktok/video", Map.of("url", "t"))).thenReturn(Map.of("aweme_detail", aweme));
        return api.video(Platform.TIKTOK, "t").duration();
    }

    private Duration instagramDuration(Object duration) {
        Map<String, Object> media = new HashMap<>(Map.of("shortcode", "s"));
        if (duration != null) {
            media.put("video_duration", duration);
        }
        when(client.get("/v1/instagram/post", Map.of("url", "i")))
                .thenReturn(Map.of("data", Map.of("xdt_shortcode_media", media)));
        return api.video(Platform.INSTAGRAM, "i").duration();
    }

    private Duration youtubeDuration(Object durationMs) {
        Map<String, Object> response = new HashMap<>(Map.of("id", "y"));
        if (durationMs != null) {
            response.put("durationMs", durationMs);
        }
        when(client.get("/v1/youtube/video", Map.of("url", "y"))).thenReturn(response);
        return api.video(Platform.YOUTUBE_SHORTS, "y").duration();
    }

    @Test
    @DisplayName("Длина TikTok в миллисекундах: число, строка; нет, ноль, минус, мусор — неизвестна")
    void tiktokDurationEdgeCases() {
        assertThat(tiktokDuration(21_160)).isEqualTo(Duration.ofMillis(21_160));
        assertThat(tiktokDuration(21_160L)).isEqualTo(Duration.ofMillis(21_160));
        assertThat(tiktokDuration("15000")).isEqualTo(Duration.ofSeconds(15));
        assertThat(tiktokDuration(" 15000 ")).isEqualTo(Duration.ofSeconds(15));
        assertThat(tiktokDuration(null)).isNull();
        assertThat(tiktokDuration(0)).isNull();
        assertThat(tiktokDuration(-5)).isNull();
        assertThat(tiktokDuration("abc")).isNull();
        assertThat(tiktokDuration(true)).isNull();
    }

    @Test
    @DisplayName("Длина Instagram в секундах с дробью: 14.966 → 14 966 мс, целое и строка тоже")
    void instagramDurationEdgeCases() {
        assertThat(instagramDuration(14.966)).isEqualTo(Duration.ofMillis(14_966));
        assertThat(instagramDuration(30)).isEqualTo(Duration.ofSeconds(30));
        assertThat(instagramDuration("14.5")).isEqualTo(Duration.ofMillis(14_500));
        assertThat(instagramDuration(0.0004)).isNull();
        assertThat(instagramDuration(0)).isNull();
        assertThat(instagramDuration(null)).isNull();
        assertThat(instagramDuration("")).isNull();
    }

    @Test
    @DisplayName("Длина YouTube в durationMs: дробные миллисекунды округляются; нет поля — неизвестна")
    void youtubeDurationEdgeCases() {
        assertThat(youtubeDuration(58_000)).isEqualTo(Duration.ofSeconds(58));
        assertThat(youtubeDuration(58_123.6)).isEqualTo(Duration.ofMillis(58_124));
        assertThat(youtubeDuration("58000")).isEqualTo(Duration.ofSeconds(58));
        assertThat(youtubeDuration(null)).isNull();
        assertThat(youtubeDuration(0)).isNull();
    }

    @Test
    @DisplayName("TikTok: длина берётся из video.duration, а не из длины звука music.duration")
    void tiktokDurationIgnoresMusic() {
        when(client.get("/v2/tiktok/video", Map.of("url", "m"))).thenReturn(Map.of("aweme_detail", Map.of(
                "aweme_id", "1",
                "music", Map.of("duration", 60),
                "video", Map.of("duration", 9_000))));

        assertThat(api.video(Platform.TIKTOK, "m").duration()).isEqualTo(Duration.ofSeconds(9));
    }

    @Test
    @DisplayName("Старый конструктор ScrapeVideo без длины — длина неизвестна")
    void legacyConstructorHasNoDuration() {
        assertThat(new ScrapeVideo("42", "nick", 1L, null, null, null, null, null).duration()).isNull();
    }
}
