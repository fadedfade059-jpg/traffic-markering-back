package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.moderation.Moderator;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModerationQueueRulesTest {

    @Test
    void windowWithinDay() {
        assertTrue(Moderator.inWindow(10, 10, 19));
        assertTrue(Moderator.inWindow(18, 10, 19));
        assertFalse(Moderator.inWindow(19, 10, 19));
        assertFalse(Moderator.inWindow(9, 10, 19));
    }

    @Test
    void windowOverMidnightAndAroundTheClock() {
        assertTrue(Moderator.inWindow(23, 22, 6));
        assertTrue(Moderator.inWindow(2, 22, 6));
        assertFalse(Moderator.inWindow(6, 22, 6));
        assertFalse(Moderator.inWindow(12, 22, 6));
        assertTrue(Moderator.inWindow(15, 0, 0));
    }

    @Test
    void worksAtUsesModeratorOffset() {
        Moderator moderator = Moderator.builder().username("ivan_moder").utcOffset("+03:00").workFrom(10).workTo(19).build();
        // 07:30 UTC = 10:30 по UTC+3
        assertTrue(moderator.worksAt(Instant.parse("2026-11-26T07:30:00Z")));
        // 16:00 UTC = 19:00 по UTC+3 — окно уже закрыто
        assertFalse(moderator.worksAt(Instant.parse("2026-11-26T16:00:00Z")));
        assertEquals("10:00–19:00 (UTC+3)", moderator.scheduleLabel());
    }

    @Test
    void unscheduledOrPausedModeratorGetsNothing() {
        Instant now = Instant.parse("2026-11-26T10:00:00Z");
        Moderator fresh = Moderator.builder().username("ivan_moder").chatId(1L).build();
        assertFalse(fresh.available(now));
        Moderator paused = Moderator.builder().username("ivan_moder").chatId(1L)
                .utcOffset("+00:00").workFrom(0).workTo(0).paused(true).build();
        assertFalse(paused.available(now));
        paused.setPaused(false);
        assertFalse(paused.available(now));
        paused.setTelegramId(1L);
        assertTrue(paused.available(now));
        paused.setChatId(-100L);
        assertFalse(paused.available(now));
        assertEquals("круглосуточно (UTC)", paused.scheduleLabel());
    }

    @Test
    void normalizesUsernames() {
        assertEquals("ivan_petrov", ModeratorRoster.normalize("@Ivan_Petrov"));
        assertEquals("ivan_petrov", ModeratorRoster.normalize("https://t.me/ivan_petrov"));
        assertEquals("ivan_petrov", ModeratorRoster.normalize(" ivan_petrov "));
        assertNull(ModeratorRoster.normalize("@ab"));
        assertNull(ModeratorRoster.normalize("иван"));
    }

    @Test
    void parsesListFromTextarea() {
        assertEquals(List.of("ivan_moder", "maria_check", "oleg_qa"),
                ModeratorRoster.parse(List.of("@ivan_moder, @maria_check\n@oleg_qa", "@IVAN_MODER")));
        assertThrows(ResponseStatusException.class, () -> ModeratorRoster.parse(List.of("@ivan_moder что-то")));
    }

    @Test
    void captionFitsTelegramLimit() {
        ModerationCard.Data data = new ModerationCard.Data("A1B2C3D4", "Кампания ".repeat(20), "Требование ".repeat(300),
                "Креатор", "TikTok", "https://www.tiktok.com/@user/video/1234567890123456789", "Юмор", 15_000L,
                FraudStatus.SUSPICIOUS, 40, "stats-recordings/s.mp4", 12500L, 750L, false, new ModerationCard.History(10, 4, 2),
                false, "https://storage.example/original?sig=1&x=2", null, false);
        String text = ModerationCard.text(data, Instant.parse("2026-11-26T11:35:00Z"), ZoneOffset.ofHours(3), ModerationCard.Media.BOTH, null);
        String visible = text.replaceAll("<[^>]+>", "").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">");
        assertTrue(visible.length() <= ModerationCard.CAPTION_LIMIT, "длина подписи " + visible.length());
        assertTrue(text.contains("14:35"), "срок показан во времени менеджера");
        assertTrue(text.contains("Подозрение на накрутку"));
        assertTrue(text.contains("Сверить с оригиналом") && text.contains("sig=1&amp;x=2"));
        assertFalse(ModerationCard.closed(data, ModerationCard.Media.BOTH, "Принято").contains("storage.example"));
        assertTrue(text.contains("10 одобрено · 4 отклонено · 2 со снижением"));
    }

    @Test
    void recordingFallbackEscapesSignedUrlAndKeepsCaptionWithinLimit() {
        var data = new ModerationCard.Data("A1B2C3D4", "A".repeat(150), "🎼 & <гео>".repeat(100),
                "К".repeat(100), "TikTok", "https://www.tiktok.com/@user/video/1", "Т".repeat(200), 350L,
                FraudStatus.SUSPICIOUS, 45, "stats-recordings/s.mp4", 10000L, 3500L, false,
                new ModerationCard.History(10, 4, 2), true, null, null,false);
        String url = "https://storage.example/stats?sig=1&name=\"clip\"";
        String text = ModerationCard.text(data, Instant.now(), ZoneOffset.UTC, ModerationCard.Media.LINKS, url);
        assertTrue(text.contains("sig=1&amp;name=&quot;clip&quot;"));
        assertTrue(text.contains("Открыть ролик") && text.contains("Открыть запись экрана"));
        assertFalse(text.contains("выше"));
        String visible = text.replaceAll("<[^>]+>", "").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">");
        assertTrue(visible.length() <= ModerationCard.CAPTION_LIMIT);
        assertFalse(ModerationCard.closed(data, ModerationCard.Media.LINKS, "Отклонено").contains("storage.example"));
    }

    @Test
    void recordingRejectionReasonDoesNotShiftExistingCallbacks() {
        assertEquals("Запрещённый контент", ModerationCard.REASONS.get(5));
        assertEquals("На записи не видны профиль и статистика ролика", ModerationCard.REASONS.get(6));
        assertTrue(ModerationCard.reasonsKeyboard(27).toString().contains("rj:27:6"));
    }

    @Test
    void cardUsesPrivateMemoAndSnapshotViewsAndDistinguishesUnmeasuredVideos() {
        var campaign = ru.trafficmarkering.model.campaign.Campaign.builder()
                .title("Ghost VPN").description("Лишний текст из брифа").ratePerThousandKopecks(60L).build();
        var application = ru.trafficmarkering.model.application.Application.builder()
                .publicId("NGX11C41").campaign(campaign)
                .creator(ru.trafficmarkering.model.User.builder().name("Алексей").build()).build();
        String empty = ModerationCard.text(ModerationCard.Data.of(application, 0, null), Instant.now(), ZoneOffset.UTC, ModerationCard.Media.LINKS, null);
        assertTrue(empty.contains("нет замера"));
        assertFalse(empty.contains("Памятка") || empty.contains("Требования") || empty.contains("из брифа"));
        campaign.setModerationMemo("Проверить <гео> & звук\nПервые 15 секунд");
        application.setViews(90000L);
        application.setSubmittedAt(Instant.now());
        application.setBillingSnapshot(ru.trafficmarkering.model.application.ApplicationViewSnapshot.builder()
                .views(12534L).build());
        application.setBillingViews(12500L);
        application.setBaseRateKopecks(60L);
        String card = ModerationCard.text(ModerationCard.Data.of(application, 750, null), Instant.now(), ZoneOffset.UTC, ModerationCard.Media.VIDEO, null);
        assertTrue(card.contains("12\u00a0534"));
        assertTrue(card.contains("7,50\u00a0$"));
        assertTrue(card.contains("Проверить &lt;гео&gt; &amp; звук\nПервые 15 секунд"));
        assertFalse(card.contains("из брифа"));
    }

    @Test
    void manualBrandProofUsesFrozenViewsAndBothTimeZonesEvenAfterMidnight() {
        var captured = Instant.parse("2026-12-31T22:35:45Z");
        var published = Instant.parse("2026-12-28T15:00:11Z");
        var app = Application.builder().publicId("NGX11C41").brandTaskId(java.util.UUID.randomUUID())
                .campaign(Campaign.builder().title("Кампания ".repeat(20)).moderationMemo("Важно ".repeat(400)).build())
                .creator(ru.trafficmarkering.model.User.builder().name("Креатор").build())
                .platform(Platform.TIKTOK).videoUrl("https://example.test/clip").videoKey("TIKTOK:123<4>&")
                .videoPublishedAt(published).statsRecordingKey("proof/private.mp4")
                .submittedAt(captured).viewsSyncedAt(captured.plusSeconds(600)).views(88_888L)
                .billingSnapshot(ApplicationViewSnapshot.builder().capturedAt(captured)
                        .source(ViewSource.MANUAL).views(12_345L).build())
                .billingViews(8_000L).baseRateKopecks(400L).build();
        assertNull(ModerationCard.Data.of(app, 1000, null).statsRecordingKey());
        var item = new ru.trafficmarkering.brand.BrandBilling.ModerationItem(0, "source", false,
                "proof/frozen.mp4", java.util.UUID.randomUUID(), false, null);
        var data = ModerationCard.Data.of(app, 1000, null, "https://example.test/original", item);
        assertEquals(item.effectiveProofKey(), data.statsRecordingKey());
        assertEquals(item.proofVersion(), data.proof().proofVersion());
        for (var media : ModerationCard.Media.values()) {
            String text = ModerationCard.text(data, captured.plusSeconds(1800), ZoneOffset.ofHours(-5), media,
                    "https://example.test/proof");
            assertTrue(text.contains("Ручной замер") && text.contains("12\u00a0345"));
            assertFalse(text.contains("88\u00a0888") || text.contains("proof/private.mp4"));
            assertTrue(text.contains("28.12.2026 15:00:11 UTC / 28.12.2026 18:00:11 МСК"));
            assertTrue(text.contains("31.12.2026 22:35:45 UTC / 01.01.2027 01:35:45 МСК"));
            assertTrue(text.contains("TIKTOK:123&lt;4&gt;&amp;") && text.contains("Ответьте до 18:05"));
            assertTrue(text.contains("В кабинете сверьте по записи время фиксации, число просмотров"));
            assertTrue(text.contains("первичный архив с ID и временем до секунды"));
            assertTrue(text.contains("Одних минут мало") && text.contains("задним числом"));
            assertTrue(text.contains("Более поздние показания не принимаются"));
            assertTrue(text.replaceAll("<[^>]+>", "").replace("&amp;", "&").replace("&lt;", "<")
                    .replace("&gt;", ">").length() <= ModerationCard.CAPTION_LIMIT);
            assertFalse(ModerationCard.closed(data, media, "Отклонено").contains("Ручной замер"));
        }
        app.getBillingSnapshot().setSource(ViewSource.SCRAPE_CREATORS);
        assertNull(ModerationCard.Data.of(app, 1000, null).proof());
        app.getBillingSnapshot().setSource(ViewSource.MANUAL);
        app.setStatsRecordingKey(null);
        assertNull(ModerationCard.Data.of(app, 1000, null).proof());
        app.setStatsRecordingKey("proof/private.mp4");
        app.setBrandTaskId(null);
        assertNull(ModerationCard.Data.of(app, 1000, null).proof());
    }

    @Test
    void closedCardDropsDeadlineAndShowsVerdict() {
        ModerationCard.Data data = new ModerationCard.Data("A1B2C3D4", "Кампания", null, "Креатор", "TikTok",
                "https://www.tiktok.com/@user/video/1", null, null, FraudStatus.CLEAN, 0, null, null, 0L, false, null, false, null, null, false);
        String closed = ModerationCard.closed(data, ModerationCard.Media.VIDEO, ModerationCard.verdict(ApplicationStatus.REJECTED, "Нет <интеграции>", null));
        assertFalse(closed.contains("Ответьте до"));
        assertTrue(closed.endsWith("❌ <b>Отклонено</b>: Нет &lt;интеграции&gt;"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void toHoursGoAroundTheClock() {
        Map<String, Object> markup = ModerationBot.toHoursKeyboard(22);
        List<List<Map<String, Object>>> rows = (List<List<Map<String, Object>>>) markup.get("inline_keyboard");
        List<Map<String, Object>> buttons = rows.stream().flatMap(List::stream).toList();
        assertEquals(23, buttons.size());
        assertEquals("ht:22:23", buttons.get(0).get("callback_data"));
        assertEquals("ht:22:21", buttons.get(22).get("callback_data"));
    }

    @Test
    void inactiveAfterThreeMissedByDefault() {
        assertEquals(3, new ru.trafficmarkering.config.ModerationProperties().getPauseAfterMissed());
    }

    @Test
    void moderatorLabelOnVideo() {
        Moderator moderator = Moderator.builder().username("ivan_moder").displayName("Иван Петров").build();
        assertEquals("@ivan_moder (Иван Петров)", moderator.label());
        assertTrue(moderator.active());
        moderator.setPaused(true);
        assertFalse(moderator.active());
        assertEquals("@maria_check", Moderator.builder().username("maria_check").build().label());
    }

    @Test
    void minutesWord() {
        assertEquals("30 минут", ModerationBot.minutes(30));
        assertEquals("21 минута", ModerationBot.minutes(21));
        assertEquals("2 минуты", ModerationBot.minutes(2));
        assertEquals("12 минут", ModerationBot.minutes(12));
    }
}
