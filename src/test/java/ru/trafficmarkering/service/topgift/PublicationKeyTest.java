package ru.trafficmarkering.service.topgift;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.trafficmarkering.model.application.Platform.INSTAGRAM;
import static ru.trafficmarkering.model.application.Platform.TELEGRAM;
import static ru.trafficmarkering.model.application.Platform.TIKTOK;
import static ru.trafficmarkering.model.application.Platform.YOUTUBE_SHORTS;

class PublicationKeyTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "https://www.tiktok.com/@author.name/video/7420000000000000001?share_app_id=123",
            "m.tiktok.com/share/video/7420000000000000001/",
            "https://m.tiktok.com/v/7420000000000000001.html",
            "https://tiktok.com/video/7420000000000000001"
    })
    void tiktokKeepsExactDigits(String url) {
        assertEquals(new PublicationKey(TIKTOK, "7420000000000000001"), PublicationKey.fromUrl(url).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://www.instagram.com/reel/AbC_9-X/?igsh=abc",
            "https://m.instagram.com/reels/AbC_9-X",
            "instagr.am/p/AbC_9-X/",
            "https://instagram.com/author.name/reel/AbC_9-X/"
    })
    void instagramUsesCaseSensitiveShortcode(String url) {
        assertEquals(new PublicationKey(INSTAGRAM, "AbC_9-X"), PublicationKey.fromUrl(url).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://www.youtube.com/shorts/DQw4w9Wg_-Q?si=abc",
            "m.youtube.com/watch?t=3&v=DQw4w9Wg_-Q&feature=share",
            "https://youtube.com/embed/DQw4w9Wg_-Q/",
            "https://youtu.be/DQw4w9Wg_-Q?t=10#abc"
    })
    void youtubeUsesOneIdForAllLinks(String url) {
        assertEquals(new PublicationKey(YOUTUBE_SHORTS, "DQw4w9Wg_-Q"), PublicationKey.fromUrl(url).orElseThrow());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "not a url", "javascript://youtube.com/watch?v=DQw4w9Wg_-Q", "https://instagram.com.evil.example/reel/ABC",
            "https://bad.example@instagram.com/reel/AbCx", "https://tiktok.com:8000/video/123456",
            "https://vm.tiktok.com/abcd/", "https://vt.tiktok.com/abcd/?to=/video/123456",
            "https://tiktok.com/t/abcd/", "https://tiktok.com/@name?next=/video/123456",
            "https://tiktok.com/@name/video/123456xxx", "https://tiktok.com/@name/video/0123456",
            "https://m.tiktok.com/v/123456.html?next=/video/654321",
            "instagram.com/share/reel/ABC", "https://instagram.com/p/ABC/reel/XYZ",
            "instagram.com/reel/AbC%2fother", "instagram.com/p/AbC/../XYZ",
            "youtube.com/watch?v=DQw4w9Wg_-Q&v=dqw4w9Wg_-Q",
            "youtube.com/watch?v=DQw4w9Wg_-Q&%76=dqw4w9Wg_-Q",
            "youtube.com/watch?v=DQw4w9Wg_-Q&to=/shorts/dqw4w9Wg_-Q",
            "youtube.com/watch?v", "youtube.com/watch#?v=DQw4w9Wg_-Q",
            "youtube.com/shorts/DQw4w9Wg_-Q?v=dqw4w9Wg_-Q", "youtu.be/DQw4w9Wg_-Q?v=dqw4w9Wg_-Q"
    })
    void rejectsUnresolvedAndAmbiguousLinks(String url) {
        assertTrue(PublicationKey.fromUrl(url).isEmpty());
    }

    @Test
    void validatesBotIdsWithoutCoercion() {
        assertFalse(PublicationKey.valid(null, "123456"));
        assertFalse(PublicationKey.valid(INSTAGRAM, null));
        assertFalse(PublicationKey.valid(TELEGRAM, "123456"));
        assertFalse(PublicationKey.valid(TIKTOK, "12345x"));
        assertFalse(PublicationKey.valid(TIKTOK, "1".repeat(33)));
        assertFalse(PublicationKey.valid(INSTAGRAM, "a".repeat(65)));
        assertFalse(PublicationKey.valid(YOUTUBE_SHORTS, "DQw4w9Wg_-Qextra"));
        assertTrue(PublicationKey.valid(TIKTOK, "7420000000000000001"));
    }

    @Test
    void ordersGroupsByPlatformThenCaseSensitiveId() {
        var first = new PublicationKey(INSTAGRAM, "Abcdef");
        var second = new PublicationKey(INSTAGRAM, "abcdef");
        var last = new PublicationKey(TIKTOK, "123456");
        var keys = new TreeSet<>(List.of(last, first, second, first));
        assertEquals(List.of(first, second, last), List.copyOf(keys));
    }
}
