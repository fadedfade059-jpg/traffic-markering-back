package ru.trafficmarkering.service.application.video;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Краевые случаи цепочки проверок ролика. ScrapeCreators и разворот коротких ссылок замоканы:
 * в сеть тест не ходит.
 */
class VideoValidationChainEdgeTest {

    private static final String REEL = "https://www.instagram.com/reel/DLDXI0fylTC/";
    private static final String TIKTOK = "https://www.tiktok.com/@demo/video/7517114944362499342";
    private static final String TIKTOK_SHORT = "https://vm.tiktok.com/ZMabcdef/";
    private static final String SHORTS = "https://www.youtube.com/shorts/dQw4w9WgXcQ";

    private final GetterApplication getterApplication = mock(GetterApplication.class);
    private final GetterSocialAccount getterSocialAccount = mock(GetterSocialAccount.class);
    private final ShortLinkResolver shortLinkResolver = mock(ShortLinkResolver.class);
    private final ScrapeCreatorsApi api = mock(ScrapeCreatorsApi.class);
    private final User creator = User.builder().id(2L).role(Role.CREATOR).build();
    private final User other = User.builder().id(7L).role(Role.CREATOR).build();

    private Campaign campaign;

    @BeforeEach
    void setUp() {
        campaign = Campaign.builder()
                .id(UUID.randomUUID())
                .title("VPN")
                .platforms(EnumSet.allOf(Platform.class))
                .build();
        when(api.isConfigured()).thenReturn(true);
        when(shortLinkResolver.resolve(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(getterApplication.getActiveByVideoKey(any())).thenReturn(Optional.empty());
        SocialAccount account = SocialAccount.builder().externalId("111").username("Creator.Nick").build();
        for (Platform platform : Platform.values()) {
            when(getterSocialAccount.getActiveByUserIdAndPlatform(2L, platform)).thenReturn(Optional.of(account));
            when(getterSocialAccount.getAllActiveByUserIdAndPlatform(2L, platform)).thenReturn(List.of(account));
        }
    }

    private VideoValidationChain chain(boolean scrape) {
        return new VideoValidationChain(getterApplication, getterSocialAccount, shortLinkResolver, api,
                new SocialIntegration(scrape));
    }

    private CheckedVideo check(boolean scrape, String url) {
        return check(scrape, url, new Application());
    }

    private CheckedVideo check(boolean scrape, String url, Application application) {
        return chain(scrape).check(new VideoSubmission(campaign, creator, application, url));
    }

    private void scraped(Platform platform, String url, ScrapeVideo video) {
        when(api.video(platform, url)).thenReturn(video);
    }

    private static ScrapeVideo own(Long views, Duration duration) {
        return new ScrapeVideo("111", "creator.nick", views, null, null, null, null, null, duration);
    }

    private static void rejected(Runnable call, HttpStatus status, String reason) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
            assertThat(e.getStatusCode()).isEqualTo(status);
            assertThat(e.getReason()).contains(reason);
        });
    }

    private Application existing(User author, String title) {
        return Application.builder()
                .id(UUID.randomUUID())
                .creator(author)
                .campaign(Campaign.builder().id(UUID.randomUUID()).title(title).build())
                .build();
    }

    // ---------- Площадка ----------

    @Test
    @DisplayName("Ссылка не на YouTube, TikTok или Instagram — 400 ещё до базы и площадки")
    void unknownHostIsRejected() {
        rejected(() -> check(true, "https://vimeo.com/12345"), HttpStatus.BAD_REQUEST, "Не удалось определить площадку");
        rejected(() -> check(true, "не ссылка"), HttpStatus.BAD_REQUEST, "Не удалось определить площадку");
        rejected(() -> check(true, "   "), HttpStatus.BAD_REQUEST, "Не удалось определить площадку");
        verify(getterSocialAccount, never()).getActiveByUserIdAndPlatform(any(), any());
        verify(getterApplication, never()).getActiveByVideoKey(any());
        verify(api, never()).video(any(), any());
    }

    @Test
    @DisplayName("Похожий домен (notyoutube.com) площадкой не считается")
    void lookalikeHostIsRejected() {
        rejected(() -> check(false, "https://notyoutube.com/shorts/dQw4w9WgXcQ"),
                HttpStatus.BAD_REQUEST, "Не удалось определить площадку");
    }

    @Test
    @DisplayName("Поддомены площадки (m.youtube.com, vm.tiktok.com) распознаются")
    void subdomainsAreRecognized() {
        assertThat(check(false, "https://m.youtube.com/shorts/dQw4w9WgXcQ").platform())
                .isEqualTo(Platform.YOUTUBE_SHORTS);
        assertThat(check(false, TIKTOK_SHORT).platform()).isEqualTo(Platform.TIKTOK);
    }

    @Test
    @DisplayName("Объявление без площадок не принимает ничего, и в тексте нет пустого «подходят только»")
    void campaignWithoutPlatformsAcceptsNothing() {
        campaign.setPlatforms(new HashSet<>());

        assertThatThrownBy(() -> check(false, SHORTS)).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
            assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.getReason()).isEqualTo("Объявление не принимает ролики с YouTube Shorts");
        });
    }

    @Test
    @DisplayName("Площадку проверяем раньше длины: ролик с чужой площадки не тратит запрос в ScrapeCreators")
    void wrongPlatformDoesNotSpendScrapeRequest() {
        campaign.setPlatforms(EnumSet.of(Platform.TIKTOK));
        campaign.setMinVideoSeconds(30);
        campaign.setMinPaidViews(1_000L);

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "подходят только TikTok");
        verify(api, never()).video(any(), any());
    }

    // ---------- Аккаунт и повтор ролика ----------

    @Test
    @DisplayName("Аккаунт привязан к другой площадке — просим привязать нужную")
    void accountOfAnotherPlatformDoesNotCount() {
        when(getterSocialAccount.getActiveByUserIdAndPlatform(2L, Platform.YOUTUBE_SHORTS)).thenReturn(Optional.empty());

        rejected(() -> check(true, SHORTS), HttpStatus.BAD_REQUEST, "Привяжите аккаунт YouTube Shorts");
        verify(getterApplication, never()).getActiveByVideoKey(any());
    }

    @Test
    @DisplayName("Свой ролик уже подан по другому объявлению — 409 с названием того объявления")
    void ownVideoInAnotherApplicationConflicts() {
        when(getterApplication.getActiveByVideoKey(any())).thenReturn(Optional.of(existing(creator, "Игры")));

        rejected(() -> check(true, SHORTS), HttpStatus.CONFLICT, "уже подан по объявлению «Игры»");
        verify(api, never()).video(any(), any());
    }

    @Test
    @DisplayName("Ролик подан другим креатором — 409 без названия чужого объявления")
    void someoneElsesSubmissionConflictsWithoutDetails() {
        when(getterApplication.getActiveByVideoKey(any())).thenReturn(Optional.of(existing(other, "Секретный оффер")));

        assertThatThrownBy(() -> check(true, SHORTS)).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
            assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(e.getReason()).contains("другим креатором").doesNotContain("Секретный оффер");
        });
    }

    @Test
    @DisplayName("Повторный расчёт по той же работе с тем же роликом — не дубль")
    void sameApplicationIsNotADuplicate() {
        Application work = existing(creator, "VPN");
        when(getterApplication.getActiveByVideoKey(any())).thenReturn(Optional.of(work));
        scraped(Platform.YOUTUBE_SHORTS, SHORTS, own(100L, Duration.ofSeconds(40)));

        assertThat(check(true, SHORTS, work).platform()).isEqualTo(Platform.YOUTUBE_SHORTS);
    }

    @Test
    @DisplayName("Новый отклик без id не совпадает с найденным, даже если тот тоже без id")
    void newApplicationWithoutIdIsStillDuplicate() {
        Application found = existing(creator, "Игры");
        found.setId(null);
        when(getterApplication.getActiveByVideoKey(any())).thenReturn(Optional.of(found));

        rejected(() -> check(false, SHORTS), HttpStatus.CONFLICT, "уже подан");
    }

    @Test
    @DisplayName("Один ролик в разном написании ссылки (youtu.be, watch?v=, shorts/) — один ключ")
    void sameVideoDifferentLinksShareKey() {
        String shorts = check(false, SHORTS).videoKey();
        String watch = check(false, "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=5").videoKey();
        String shortHost = check(false, "https://youtu.be/dQw4w9WgXcQ").videoKey();

        assertThat(watch).isEqualTo(shorts);
        assertThat(shortHost).isEqualTo(shorts);
    }

    // ---------- Короткие ссылки ----------

    @Test
    @DisplayName("Короткая ссылка TikTok разворачивается, и дальше вся цепочка работает с полной")
    void shortTiktokLinkIsResolvedBeforeScrapeAndKey() {
        campaign.setMinVideoSeconds(10);
        when(shortLinkResolver.resolve(TIKTOK_SHORT)).thenReturn(TIKTOK);
        scraped(Platform.TIKTOK, TIKTOK, own(500L, Duration.ofSeconds(20)));

        CheckedVideo video = check(true, TIKTOK_SHORT);

        assertThat(video.videoUrl()).isEqualTo(TIKTOK);
        assertThat(video.videoKey()).isEqualTo("TIKTOK:7517114944362499342");
        verify(api).video(Platform.TIKTOK, TIKTOK);
        verify(api, never()).video(Platform.TIKTOK, TIKTOK_SHORT);
    }

    @Test
    @DisplayName("Полную ссылку не разворачиваем: лишнего похода в сеть нет")
    void fullLinkIsNotResolved() {
        check(false, TIKTOK);
        check(false, SHORTS);

        verify(shortLinkResolver, never()).resolve(anyString());
    }

    @Test
    @DisplayName("Короткая ссылка не развернулась — работаем с тем, что прислали")
    void unresolvedShortLinkIsKeptAsIs() {
        when(shortLinkResolver.resolve(TIKTOK_SHORT)).thenReturn(TIKTOK_SHORT);

        CheckedVideo video = check(false, TIKTOK_SHORT);

        assertThat(video.videoUrl()).isEqualTo(TIKTOK_SHORT);
        assertThat(video.videoKey()).startsWith("TIKTOK:");
    }

    @Test
    @DisplayName("Короткая ссылка разворачивается один раз, сколько бы правил её ни спросили")
    void shortLinkIsResolvedOnce() {
        campaign.setMinVideoSeconds(10);
        campaign.setMinPaidViews(10L);
        when(shortLinkResolver.resolve(TIKTOK_SHORT)).thenReturn(TIKTOK);
        scraped(Platform.TIKTOK, TIKTOK, own(500L, Duration.ofSeconds(20)));

        check(true, TIKTOK_SHORT);

        verify(shortLinkResolver).resolve(TIKTOK_SHORT);
    }

    // ---------- Автор ролика ----------

    @Test
    @DisplayName("В ответе нет id автора — сверяем по нику без учёта регистра")
    void ownershipFallsBackToUsername() {
        scraped(Platform.INSTAGRAM, REEL, new ScrapeVideo(null, "CREATOR.NICK", 10L, null, null, null, null, null));

        assertThat(check(true, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    @DisplayName("id автора в ответе есть и чужой — совпадение ника не спасает")
    void foreignIdWithSameUsernameIsRejected() {
        scraped(Platform.INSTAGRAM, REEL, new ScrapeVideo("999", "creator.nick", 10L, null, null, null, null, null));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "@creator.nick");
    }

    @Test
    @DisplayName("Площадка не отдала ни id, ни ник — ролик не принимаем, в тексте «неизвестного автора»")
    void anonymousVideoIsRejected() {
        scraped(Platform.INSTAGRAM, REEL, new ScrapeVideo(null, null, 10L, null, null, null, null, null));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "неизвестного автора");
    }

    @Test
    @DisplayName("Чужой ролик отсекается до длины и просмотров: креатор видит причину про автора")
    void ownershipIsReportedBeforeDurationAndViews() {
        campaign.setMinVideoSeconds(60);
        campaign.setMinPaidViews(1_000_000L);
        scraped(Platform.INSTAGRAM, REEL, new ScrapeVideo("999", "famous", 1L, null, null, null, null, null,
                Duration.ofSeconds(3)));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "@famous");
    }

    @Test
    @DisplayName("ScrapeCreators ответил 422 — это ролик креатора недоступен, а не сбой")
    void unprocessableIsCreatorError() {
        when(api.video(Platform.INSTAGRAM, REEL)).thenThrow(new ScrapeCreatorsException(422, "private"));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "доступен всем");
    }

    @Test
    @DisplayName("Сбой ScrapeCreators (500, 429) — 502, креатор пробует позже")
    void serverErrorsAreBadGateway() {
        when(api.video(Platform.INSTAGRAM, REEL)).thenThrow(new ScrapeCreatorsException(500, "boom"));
        rejected(() -> check(true, REEL), HttpStatus.BAD_GATEWAY, "через пару минут");

        doThrow(new ScrapeCreatorsException(429, "rate limit")).when(api).video(Platform.INSTAGRAM, REEL);
        rejected(() -> check(true, REEL), HttpStatus.BAD_GATEWAY, "через пару минут");
    }

    // ---------- Длина ----------

    @Test
    @DisplayName("Длина ровно на минимуме — проходит")
    void durationExactlyAtMinimumPasses() {
        campaign.setMinVideoSeconds(30);
        scraped(Platform.INSTAGRAM, REEL, own(10L, Duration.ofSeconds(30)));

        assertThat(check(true, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    @DisplayName("29,4 с при минимуме 30 округляется до 29 — отказ; 29,5 — уже 30, проходит")
    void durationRoundingBoundary() {
        campaign.setMinVideoSeconds(30);
        scraped(Platform.INSTAGRAM, REEL, own(10L, Duration.ofMillis(29_400)));
        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "Ролик длится 29 сек");

        scraped(Platform.INSTAGRAM, REEL, own(10L, Duration.ofMillis(29_500)));
        assertThat(check(true, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    @DisplayName("Ролик меньше секунды — «0 сек» в тексте")
    void subSecondVideo() {
        campaign.setMinVideoSeconds(5);
        scraped(Platform.INSTAGRAM, REEL, own(10L, Duration.ofMillis(400)));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "Ролик длится 0 сек, а объявление принимает ролики от 5 сек");
    }

    @Test
    @DisplayName("Минимум в минутах: «от 2 мин», длина ролика — «1 мин 59 сек»")
    void minutesInMessage() {
        campaign.setMinVideoSeconds(120);
        scraped(Platform.INSTAGRAM, REEL, own(10L, Duration.ofSeconds(119)));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "Ролик длится 1 мин 59 сек, а объявление принимает ролики от 2 мин");
    }

    @Test
    @DisplayName("minVideoSeconds = 0, минус или не задан — правило выключено; 1 — включено")
    void zeroOrMissingMinDurationIsOff() {
        MinDurationRule rule = new MinDurationRule();
        campaign.setMinVideoSeconds(0);
        assertThat(rule.appliesTo(campaign)).isFalse();
        campaign.setMinVideoSeconds(-5);
        assertThat(rule.appliesTo(campaign)).isFalse();
        campaign.setMinVideoSeconds(null);
        assertThat(rule.appliesTo(campaign)).isFalse();
        campaign.setMinVideoSeconds(1);
        assertThat(rule.appliesTo(campaign)).isTrue();
    }

    @Test
    @DisplayName("Длина короче минимума, но порог выключен (0) — ролик проходит в режиме ScrapeCreators")
    void zeroMinDurationLetsShortVideoThrough() {
        campaign.setMinVideoSeconds(0);
        scraped(Platform.INSTAGRAM, REEL, own(10L, Duration.ofSeconds(1)));

        assertThat(check(true, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    @DisplayName("Фото или карусель в Instagram: ни длины, ни просмотров — ролик проходит, решает модератор")
    void photoPostWithoutDurationAndViewsPasses() {
        campaign.setMinVideoSeconds(30);
        campaign.setMinPaidViews(1_000L);
        scraped(Platform.INSTAGRAM, REEL, own(null, null));

        assertThat(check(true, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    @DisplayName("Ключа ScrapeCreators нет, режим OAuth: условия заданы, но проверить нечем — ролик проходит")
    void oauthWithoutKeySkipsDurationAndViews() {
        when(api.isConfigured()).thenReturn(false);
        campaign.setMinVideoSeconds(30);
        campaign.setMinPaidViews(1_000L);

        assertThat(check(false, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
        verify(api, never()).video(any(), any());
    }

    @Test
    @DisplayName("Режим OAuth с ключом ScrapeCreators: ни автора, ни длины, ни просмотров через него не сверяем")
    void oauthWithKeyDoesNotAskScrapeCreators() {
        campaign.setMinVideoSeconds(30);
        campaign.setMinPaidViews(1_000L);
        scraped(Platform.INSTAGRAM, REEL, new ScrapeVideo("999", "famous", 1L, null, null, null, null, null,
                Duration.ofSeconds(2)));

        assertThat(check(false, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
        verify(api, never()).video(any(), any());
    }

    @Test
    @DisplayName("Режим OAuth и minPaidViews: ScrapeCreators не вызывается — деньги считает OAuth-провайдер")
    void oauthWithMinViewsDoesNotCallScrapeCreators() {
        campaign.setMinPaidViews(1_000L);

        check(false, REEL);

        verify(api, never()).video(any(), any());
        verify(api, never()).isConfigured();
    }

    @Test
    @DisplayName("Режим OAuth: ScrapeCreators лежит или не находит ролик — подачу это не роняет")
    void oauthIgnoresScrapeCreatorsOutage() {
        campaign.setMinVideoSeconds(30);
        campaign.setMinPaidViews(1_000L);
        when(api.video(Platform.INSTAGRAM, REEL)).thenThrow(new ScrapeCreatorsException(503, "down"));
        assertThat(check(false, REEL).platform()).isEqualTo(Platform.INSTAGRAM);

        doThrow(new ScrapeCreatorsException(404, "not_found")).when(api).video(Platform.INSTAGRAM, REEL);
        assertThat(check(false, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    @Test
    @DisplayName("Режим ScrapeCreators: сбой при заданных условиях — 502 от правила автора, как и без условий")
    void scrapeModeOutageStillBlocks() {
        campaign.setMinVideoSeconds(30);
        when(api.video(Platform.INSTAGRAM, REEL)).thenThrow(new ScrapeCreatorsException(503, "down"));

        rejected(() -> check(true, REEL), HttpStatus.BAD_GATEWAY, "через пару минут");
    }

    // ---------- Просмотры ----------

    @Test
    @DisplayName("Просмотров ровно минимум — проходит, на один меньше — отказ")
    void viewsBoundary() {
        campaign.setMinPaidViews(1_000L);
        scraped(Platform.INSTAGRAM, REEL, own(1_000L, null));
        assertThat(check(true, REEL).platform()).isEqualTo(Platform.INSTAGRAM);

        scraped(Platform.INSTAGRAM, REEL, own(999L, null));
        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "У ролика 999 просмотров");
    }

    @Test
    @DisplayName("Ноль просмотров у свежего ролика — отказ с советом подать позже")
    void zeroViewsIsRejectedWithAdvice() {
        campaign.setMinPaidViews(1L);
        scraped(Platform.INSTAGRAM, REEL, own(0L, null));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "Подайте его, когда наберёт");
    }

    @Test
    @DisplayName("Большие числа в тексте с разделителем разрядов")
    void bigNumbersAreGrouped() {
        campaign.setMinPaidViews(1_000_000L);
        scraped(Platform.INSTAGRAM, REEL, own(999_999L, null));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "У ролика 999 999 просмотров, а объявление платит за ролики от 1 000 000");
    }

    @Test
    @DisplayName("minPaidViews = 0, минус или не задан — правило выключено; 1 — включено")
    void zeroMinViewsIsOff() {
        MinViewsRule rule = new MinViewsRule();
        campaign.setMinPaidViews(0L);
        assertThat(rule.appliesTo(campaign)).isFalse();
        campaign.setMinPaidViews(-1L);
        assertThat(rule.appliesTo(campaign)).isFalse();
        campaign.setMinPaidViews(null);
        assertThat(rule.appliesTo(campaign)).isFalse();
        campaign.setMinPaidViews(1L);
        assertThat(rule.appliesTo(campaign)).isTrue();
    }

    @Test
    @DisplayName("Длина не прошла — до просмотров не доходим, причина про длину")
    void durationIsReportedBeforeViews() {
        campaign.setMinVideoSeconds(30);
        campaign.setMinPaidViews(1_000L);
        scraped(Platform.INSTAGRAM, REEL, own(5L, Duration.ofSeconds(10)));

        rejected(() -> check(true, REEL), HttpStatus.BAD_REQUEST, "Ролик длится 10 сек");
    }

    @Test
    @DisplayName("Короткий ролик проходит, если у объявления только порог просмотров")
    void onlyViewsConditionIgnoresDuration() {
        campaign.setMinPaidViews(100L);
        scraped(Platform.INSTAGRAM, REEL, own(200L, Duration.ofSeconds(1)));

        assertThat(check(true, REEL).platform()).isEqualTo(Platform.INSTAGRAM);
    }

    // ---------- Результат ----------

    @Test
    @DisplayName("Ролик кладётся в отклик: площадка, полная ссылка, ключ; статус не меняется")
    void checkedVideoIsAppliedToApplication() {
        Application application = new Application();
        application.setStatus(ru.trafficmarkering.model.application.ApplicationStatus.IN_PROGRESS);

        check(false, SHORTS, application).applyTo(application);

        assertThat(application.getPlatform()).isEqualTo(Platform.YOUTUBE_SHORTS);
        assertThat(application.getVideoUrl()).isEqualTo(SHORTS);
        assertThat(application.getVideoKey()).isEqualTo("YOUTUBE_SHORTS:dQw4w9WgXcQ");
        assertThat(application.getStatus())
                .isEqualTo(ru.trafficmarkering.model.application.ApplicationStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Цепочка не хранит состояние между подачами: второй ролик проверяется заново")
    void chainIsStateless() {
        campaign.setMinVideoSeconds(30);
        VideoValidationChain chain = chain(true);
        scraped(Platform.INSTAGRAM, REEL, own(10L, Duration.ofSeconds(40)));
        scraped(Platform.TIKTOK, TIKTOK, own(10L, Duration.ofSeconds(5)));

        chain.check(new VideoSubmission(campaign, creator, new Application(), REEL));
        assertThatThrownBy(() -> chain.check(new VideoSubmission(campaign, creator, new Application(), TIKTOK)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("5 сек");
    }
}
