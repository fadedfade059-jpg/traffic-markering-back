package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO;
import ru.trafficmarkering.service.admin.ReferralAnalytics;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.CampaignRow;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.PlatformRow;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO.VideoMetrics;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.repository.DigestRepository;
import ru.trafficmarkering.repository.SeriesStep;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.admin.VideoAnalyticsService;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ModerationDigestTest {

    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 31);
    private final ModerationTelegram telegram = mock(ModerationTelegram.class);
    private final DigestRepository subscriptions = mock(DigestRepository.class);
    private final VideoAnalyticsService analytics = mock(VideoAnalyticsService.class);
    private final TrafficLinkService traffic = mock(TrafficLinkService.class);
    private final ReferralAnalytics referrals = mock(ReferralAnalytics.class);
    private final ModerationDigest digest = new ModerationDigest(telegram, subscriptions, analytics, traffic, referrals);

    @Test
    void reportsCalendarDayAndChecksEachRecipientAgainBeforeSending() {
        var client = mock(TelegramClient.class);
        var now = Instant.parse("2027-01-01T07:00:00Z");
        var from = Instant.parse("2026-12-30T21:00:00Z");
        var to = Instant.parse("2026-12-31T21:00:00Z");
        UUID active = UUID.randomUUID();
        UUID removed = UUID.randomUUID();
        ReflectionTestUtils.setField(digest, "siteUrl", "https://example.com/");
        when(telegram.enabled()).thenReturn(true);
        when(telegram.client()).thenReturn(client);
        when(subscriptions.due(DAY, now, now)).thenReturn(List.of(removed, active));
        when(subscriptions.claim(active, DAY, now, now)).thenReturn(Optional.of(123L));
        when(analytics.summary(from, to, MSK)).thenReturn(data(VideoMetrics.ZERO, List.of()));
        when(traffic.countVisits(from, to)).thenReturn(41L);
        when(referrals.summary(from, to)).thenReturn(referralSummary());
        digest.dispatch(now);
        verify(subscriptions).claim(removed, DAY, now, now);
        verify(client).sendMessage(eq(123L), contains("Переходов по ссылкам за день — 41"),
                argThat(m -> m.toString().contains("https://example.com/app/admin/dashboard")), isNull());
        verify(subscriptions).sent(active, DAY);
    }

    @Test
    void briefUsesEscapedTopFiveCampaignsAndShowsNoFinancials() {
        var metrics = new VideoMetrics(9, 6, 1, 5, 2, 3, 840, 722, 987);
        var offers = IntStream.rangeClosed(1, 6).mapToObj(i -> new CampaignRow(UUID.randomUUID(),
                "Оффер " + i + " <&>\n" + "🙂".repeat(80), CampaignStatus.ACTIVE, metrics)).toList();
        String text = ModerationDigest.format(DAY, data(metrics, offers), 17);
        assertThat(text).contains("31.12.2026", "Одобрено 5, из них со снижением 2", "TikTok · 12",
                        "Оффер 5 &lt;&amp;&gt;", "…", "Просмотры 840, у одобренных 722")
                .doesNotContain("Оффер 6", "<&>", "987", "\uFFFD").hasSizeLessThan(4096);
    }

    @Test
    void unrelatedCommandsAndPlainStartStayWithModeration() {
        assertThat(digest.handle(1L, null, "/start", "")).isFalse();
        assertThat(digest.handle(1L, null, "/off", "")).isFalse();
        assertThat(digest.handle(1L, null, "/stats", "")).isFalse();
        verifyNoInteractions(telegram, subscriptions, analytics, traffic);
    }

    private ReferralAnalyticsDTO referralSummary() {
        var counts = new ReferralAnalyticsDTO.Counts(9, 3, 1, 2, ReferralAnalyticsDTO.Money.of(1000, 50));
        return new ReferralAnalyticsDTO(null, Instant.EPOCH, counts,
                List.of(new ReferralAnalyticsDTO.ByRole("CREATOR", "CREATOR", counts)), List.of(), List.of(), null);
    }

    @Test
    void sameDigestHidesFinancialAmountsUnlessSubscriptionAllowsThem() {
        var summary = new ModerationDigest.Summary("Сводка", referralSummary());
        assertThat(summary.text(false)).contains("Регистраций 9", "Первый ролик с начислением · 3", "Первое пополнение · 0")
                .doesNotContain("$", "Комиссия", "Остаток");
        assertThat(summary.text(true)).contains("Комиссия по начислениям 10,00 $", "Партнёрам 0,50 $", "Остаток Offer 9,50 $");
    }

    private VideoAnalyticsDTO data(VideoMetrics total, List<CampaignRow> campaigns) {
        return new VideoAnalyticsDTO(null, null, MSK.getId(), SeriesStep.DAY, 12, 1, 8, 3, total,
                List.of(new PlatformRow(Platform.TIKTOK, 12, 1, 8, total)), campaigns, List.of());
    }
}
