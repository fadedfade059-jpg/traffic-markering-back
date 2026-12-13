package ru.trafficmarkering.service.application.video;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.social.SocialAccount;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterSocialAccount;
import ru.trafficmarkering.service.http.ShortLinkResolver;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsException;
import ru.trafficmarkering.service.scrape.ScrapeVideo;
import ru.trafficmarkering.service.social.SocialIntegration;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VideoValidationChainTest {

    private static final String URL = "https://www.instagram.com/reel/DLDXI0fylTC/";

    private final GetterApplication getterApplication = mock(GetterApplication.class);
    private final GetterSocialAccount getterSocialAccount = mock(GetterSocialAccount.class);
    private final ScrapeCreatorsApi api = mock(ScrapeCreatorsApi.class);
    private final User creator = User.builder().id(2L).role(Role.CREATOR).build();

    private Campaign campaign;

    @BeforeEach
    void setUp() {
        campaign = Campaign.builder()
                .id(UUID.randomUUID())
                .title("VPN")
                .platforms(EnumSet.of(Platform.INSTAGRAM, Platform.TIKTOK))
                .build();
        when(api.isConfigured()).thenReturn(true);
        when(getterApplication.getActiveByVideoKey(any())).thenReturn(Optional.empty());
        when(getterSocialAccount.getActiveByUserIdAndPlatform(2L, Platform.INSTAGRAM))
                .thenReturn(Optional.of(SocialAccount.builder().externalId("111").username("first").build()));
        when(getterSocialAccount.getAllActiveByUserIdAndPlatform(2L, Platform.INSTAGRAM)).thenReturn(List.of(
                SocialAccount.builder().externalId("111").username("first").build(),
                SocialAccount.builder().externalId("222").username("second").build()));
    }

    private VideoValidationChain chain(boolean scrape) {
        return new VideoValidationChain(getterApplication, getterSocialAccount, new ShortLinkResolver(), api,
                new SocialIntegration(scrape));
    }

    private CheckedVideo check(boolean scrape, String url) {
        return chain(scrape).check(new VideoSubmission(campaign, creator, new Application(), url));
    }

    private void scraped(String authorId, Long views, Duration duration) {
        when(api.video(Platform.INSTAGRAM, URL))
                .thenReturn(new ScrapeVideo(authorId, "someone", views, null, null, null, null, null, duration));
    }

    private static void rejected(Runnable call, HttpStatus status, String reason) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
            assertThat(e.getStatusCode()).isEqualTo(status);
            assertThat(e.getReason()).contains(reason);
        });
    }

    @Test
    void withoutConditionsInOauthModeNothingIsScraped() {
        CheckedVideo video = check(false, URL);

        assertThat(video.platform()).isEqualTo(Platform.INSTAGRAM);
        assertThat(video.videoUrl()).isEqualTo(URL);
        assertThat(video.videoKey()).isNotBlank();
        verify(api, never()).video(any(), any());
    }

    @Test
    void platformIsCheckedFirst() {
        rejected(() -> check(true, "https://www.youtube.com/shorts/dQw4w9WgXcQ"),
                HttpStatus.BAD_REQUEST, "подходят только Instagram, TikTok");
        verify(getterSocialAccount, never()).getActiveByUserIdAndPlatform(any(), any());
        verify(api, never()).video(any(), any());
    }

    @Test
    void creatorWithoutLinkedAccountIsAskedToLinkOne() {
        rejected(() -> check(true, "https://www.tiktok.com/@demo/video/7517114944362499342"),
                HttpStatus.BAD_REQUEST, "Привяжите аккаунт TikTok");
        verify(api, never()).video(any(), any());
    }

    @Test
    void videoFromAnyLinkedAccountPasses() {
        scraped("222", 10L, null);

        assertThat(check(true, URL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    void someoneElsesVideoIsRejected() {
        when(api.video(Platform.INSTAGRAM, URL))
                .thenReturn(new ScrapeVideo("999", "famous", 10_000_000L, null, null, null, null, null));

        rejected(() -> check(true, URL), HttpStatus.BAD_REQUEST, "@famous");
    }

    @Test
    void scrapeModeWithoutKeyIsUnavailable() {
        when(api.isConfigured()).thenReturn(false);

        rejected(() -> check(true, URL), HttpStatus.SERVICE_UNAVAILABLE, "не настроена");
    }

    @Test
    void unavailableVideoIsRejectedAndOutageIsBadGateway() {
        when(api.video(Platform.INSTAGRAM, URL)).thenThrow(new ScrapeCreatorsException(404, "not_found"));
        rejected(() -> check(true, URL), HttpStatus.BAD_REQUEST, "Не открыли ролик");

        doThrow(new ScrapeCreatorsException(400, "not a link to a post")).when(api).video(Platform.INSTAGRAM, URL);
        rejected(() -> check(true, URL), HttpStatus.BAD_REQUEST, "ссылку на сам ролик");

        doThrow(new ScrapeCreatorsException(0, "timeout")).when(api).video(Platform.INSTAGRAM, URL);
        rejected(() -> check(true, URL), HttpStatus.BAD_GATEWAY, "попробуйте через пару минут");
    }

    @Test
    void shortVideoIsRejectedWhenCampaignSetsMinDuration() {
        campaign.setMinVideoSeconds(30);
        scraped("111", 5_000L, Duration.ofSeconds(12));

        rejected(() -> check(true, URL), HttpStatus.BAD_REQUEST, "Ролик длится 12 сек, а объявление принимает ролики от 30 сек");
    }

    @Test
    void durationRoundedLikeThePlatformShowsItPasses() {
        campaign.setMinVideoSeconds(30);
        scraped("111", 5_000L, Duration.ofMillis(29_600));

        assertThat(check(true, URL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    void unknownDurationIsLeftToModerator() {
        campaign.setMinVideoSeconds(30);
        scraped("111", 5_000L, null);

        assertThat(check(true, URL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    void oauthModeDoesNotAskScrapeCreatorsEvenWithConditions() {
        campaign.setMinVideoSeconds(90);
        campaign.setMinPaidViews(10_000L);
        scraped("999", 5L, Duration.ofSeconds(3));

        assertThat(check(false, URL).platform()).isEqualTo(Platform.INSTAGRAM);
        verify(api, never()).video(any(), any());
    }

    @Test
    void videoBelowMinPaidViewsIsRejected() {
        campaign.setMinPaidViews(10_000L);
        scraped("111", 350L, Duration.ofSeconds(40));

        rejected(() -> check(true, URL), HttpStatus.BAD_REQUEST, "У ролика 350 просмотров, а объявление платит за ролики от 10 000");
    }

    @Test
    void maxPaidViewsDoesNotRejectPopularVideo() {
        campaign.setMinPaidViews(1_000L);
        campaign.setMaxPaidViews(50_000L);
        scraped("111", 2_000_000L, Duration.ofSeconds(40));

        assertThat(check(true, URL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    void allPlatformRulesShareOneScrapeRequest() {
        campaign.setMinVideoSeconds(15);
        campaign.setMinPaidViews(1_000L);
        scraped("111", 5_000L, Duration.ofSeconds(40));

        check(true, URL);

        verify(api, times(1)).video(Platform.INSTAGRAM, URL);
    }
}
