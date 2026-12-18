package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsException;
import ru.trafficmarkering.service.scrape.ScrapeVideo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TrialVideoResolverTest {

    private static final String TIKTOK = "https://www.tiktok.com/@other_user/video/7300000000000000000";
    private final ScrapeCreatorsApi scrape = mock(ScrapeCreatorsApi.class);
    private final TrialVideoResolver resolver = new TrialVideoResolver(scrape);

    @ParameterizedTest
    @CsvSource({
            "https://www.tiktok.com/@someone/video/123456789?lang=en, TIKTOK, www.tiktok.com/@someone/video/123456789",
            "vm.tiktok.com/ZMabcdef/?_t=xyz, TIKTOK, vm.tiktok.com/ZMabcdef/",
            "https://vt.tiktok.com/ZSMabc123/, TIKTOK, vt.tiktok.com/ZSMabc123/",
            "https://www.tiktok.com/t/ZTRabc123, TIKTOK, www.tiktok.com/t/ZTRabc123",
            "http://www.instagram.com/reel/ABC123/?igsh=abc, INSTAGRAM, www.instagram.com/reel/ABC123/",
            "instagram.com/author/reels/ABC123/, INSTAGRAM, instagram.com/author/reels/ABC123/",
            "https://www.instagram.com/share/reel/ABC123/, INSTAGRAM, www.instagram.com/share/reel/ABC123/",
            "https://youtu.be/dQw4w9WgXcQ?si=abc, YOUTUBE_SHORTS, youtu.be/dQw4w9WgXcQ",
            "https://M.YouTube.com/shorts/dQw4w9WgXcQ#t=15, YOUTUBE_SHORTS, m.youtube.com/shorts/dQw4w9WgXcQ",
            "youtube.com/watch?t=10&v=dQw4w9WgXcQ&feature=share, YOUTUBE_SHORTS, youtube.com/watch?v=dQw4w9WgXcQ"
    })
    void manualViewsSkipLookupEvenForShortUrls(String raw, Platform platform, String expected) {
        assertThat(resolver.resolve(" " + raw + " ", 0L))
                .isEqualTo(new TrialVideoResolver.Video(platform, "https://" + expected, 0L));
        verifyNoInteractions(scrape);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ", "не ссылка", "https://www.tiktok.com/@someone", "https://instagram.com/author/",
            "https://www.youtube.com/@author?v=abcdefgh", "https://www.youtube.com/watch?list=abcdefg",
            "file://www.tiktok.com/@someone/video/123456789", "https://user@youtu.be/dQw4w9WgXcQ",
            "https://www.tiktok.com:8443/@someone/video/123456789", "https://youtu.be.example.org/dQw4w9WgXcQ",
            "https://other.instagram.com/reel/ABC123", "https://www.youtube.com/redirect?v=abcdefg",
            "https://www.tiktok.com/redirect/?url=https://vm.tiktok.com/ZMabcdef/",
            "https://vm.tiktok.com/ZMabcdef/%2e%2e/profile", "https://instagram.com/../reel/ABC123/",
            "https://youtu.be/bad link", "https://www.youtube.com/watch?v=abcdefg%2Fmore"
    })
    void invalidLinksStopBeforeLookingUpViews(String raw) {
        var exception = assertThrows(ResponseStatusException.class, () -> resolver.resolve(raw, null));
        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verifyNoInteractions(scrape);
    }

    @Test
    void usesPublicCounterWithoutAskingForCreatorAccount() {
        when(scrape.isConfigured()).thenReturn(true);
        when(scrape.video(Platform.TIKTOK, TIKTOK))
                .thenReturn(new ScrapeVideo("20", "other_user", 12_345L, null, null, null, null, null));
        assertThat(resolver.resolve(TIKTOK, null).views()).isEqualTo(12_345L);
    }

    @Test
    void unavailableCounterStillAllowsTesting() {
        assertThat(resolver.resolve(TIKTOK, null).views()).isNull();
        when(scrape.isConfigured()).thenReturn(true);
        when(scrape.video(Platform.TIKTOK, TIKTOK)).thenThrow(new ScrapeCreatorsException(502, "Unavailable"));
        assertThat(resolver.resolve(TIKTOK, null)).isEqualTo(new TrialVideoResolver.Video(Platform.TIKTOK, TIKTOK, null));
    }
}
