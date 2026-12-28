package ru.trafficmarkering.service.moderation;

import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO;
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO;
import ru.trafficmarkering.repository.DigestRepository;
import ru.trafficmarkering.repository.SeriesStep;
import ru.trafficmarkering.service.admin.ReferralAnalytics;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.admin.VideoAnalyticsService;
import java.util.List;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PayoutAlertsTest {

    private static final Instant CREATED = Instant.parse("2026-03-26T22:15:00Z");
    private static EmbeddedPostgres database;
    private static JdbcTemplate db;
    private final ModerationTelegram bot = mock(ModerationTelegram.class);
    private final TelegramClient client = mock(TelegramClient.class);
    private PayoutAlerts alerts;
    private long manager;

    @BeforeAll
    static void start() throws IOException {
        // Отдельная база: рассылка обходит все заявки и не должна видеть данные других тестов.
        database = EmbeddedPostgres.builder().start();
        var dataSource = database.getPostgresDatabase();
        Flyway.configure().dataSource(dataSource).load().migrate();
        db = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void stop() throws IOException {
        if (database != null) {
            database.close();
        }
    }

    @BeforeEach
    void prepare() {
        db.update("delete from users where username like 'alerts-%'");
        when(bot.enabled()).thenReturn(true);
        when(bot.client()).thenReturn(client);
        alerts = new PayoutAlerts(JdbcClient.create(db), bot);
        manager = user("FINANCE_MANAGER", 101, true);
        long owner = user("CREATOR", 102, true);
        Long wallet = db.queryForObject("insert into wallet(user_id) values (?) returning id", Long.class, owner);
        Long transaction = db.queryForObject("""
                insert into wallet_transaction(wallet_id, type, status, public_id, amount_kopecks, balance_after_kopecks, created_at)
                values (?, 'PAYOUT', 'PENDING', 'ABC12345', -10000, 0, ?) returning id
                """, Long.class, wallet, Timestamp.from(CREATED));
        db.update("""
                insert into transfer(transaction_id, tron_address, commission_kopecks, network, network_fee_kopecks)
                values (?, 'private-wallet', 1000, 'TRC20', 550)
                """, transaction);
    }

    @Test
    void explicitChatReplacesLegacyAlertsAndCannotReceiveItsLoginOwnersPayout() {
        db.update("insert into payout_chat_binding(user_id,telegram_id) values (?, 102)", manager);
        alerts.dispatch(at(0));
        verifyNoInteractions(client);
        db.update("update payout_chat_binding set telegram_id = 111 where user_id = ?", manager);
        alerts.dispatch(at(1));
        verify(client).sendMessage(eq(111L), anyString(), any(), any());
        verify(client, never()).sendMessage(eq(101L), anyString(), any(), any());
    }

    @Test
    void onlyVerifiedPrivateFinanceAccountsReceiveAmountAndNavigation() {
        long boss = user("SUPER_ADMIN", 103, true);
        long admin = user("ADMIN", 104, true);
        user("FINANCE_MANAGER", 105, false);
        user("SUPER_ADMIN", -106, true);
        alerts.dispatch(at(0));
        alerts.dispatch(at(30));

        var text = ArgumentCaptor.forClass(String.class);
        var buttons = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(101L), text.capture(), buttons.capture(), isNull());
        assertThat(text.getValue()).contains("Новая заявка", "ABC12345", "84,50 USDT", "TRC20",
                "27.03.2026 01:15 МСК", "03.04.2026 01:15 МСК").doesNotContain("private-wallet");
        assertThat(buttons.getValue().toString()).contains("pay:view:ABC12345", "pay:list:0");
        verify(client).sendMessage(eq(103L), eq(text.getValue()), eq(buttons.getValue()), isNull());
        verify(client).sendMessage(eq(104L), eq(text.getValue()), eq(buttons.getValue()), isNull());
        db.update("update users set role = 'CREATOR' where id in (?,?)", manager, admin);
        db.update("update studio_profile set telegram_linked_at = null where user_id = ?", boss);
        alerts.dispatch(at(144 * 3600));
        verifyNoMoreInteractions(client);
    }

    @Test
    void creatorWithAdminRoleDoesNotReceiveTheirOwnPayout() {
        db.update("update users set role = 'ADMIN' where id in (select user_id from studio_profile where telegram_id = 102)");
        alerts.dispatch(at(0));
        verify(client).sendMessage(eq(101L), contains("ABC12345"), any(), isNull());
        verifyNoMoreInteractions(client);
    }

    @Test
    void reminderUsesVideoApprovalEvenWhenWithdrawalWasJustSubmitted() {
        db.update("update transfer set payout_approved_at = ?", Timestamp.from(CREATED.minusSeconds(144 * 3600)));
        alerts.dispatch(at(0));
        alerts.dispatch(at(23 * 3600L));
        alerts.dispatch(at(24 * 3600L));
        var text = ArgumentCaptor.forClass(String.class);
        verify(client, times(3)).sendMessage(eq(101L), text.capture(), any(), isNull());
        assertThat(text.getAllValues()).satisfiesExactly(
                s -> assertThat(s).contains("суток", "Подана: 27.03.2026", "Одобрение ролика: 21.03.2026", "Срок: 28.03.2026"),
                s -> assertThat(s).contains("час"),
                s -> assertThat(s).contains("Срок выплаты истёк"));
    }

    @Test
    void sendsOnlyCurrentReminderAtEachThresholdWithoutClosingPayout() {
        for (long hours : new long[]{0, 144, 167, 168}) {
            if (hours > 0) {
                alerts.dispatch(at(hours * 3600 - 1));
            }
            alerts.dispatch(at(hours * 3600));
            alerts.dispatch(at(hours * 3600 + 1));
        }
        alerts.dispatch(at(240 * 3600));
        var text = ArgumentCaptor.forClass(String.class);
        verify(client, times(4)).sendMessage(eq(101L), text.capture(), any(), isNull());
        assertThat(text.getAllValues()).satisfiesExactly(
                s -> assertThat(s).contains("Новая заявка"),
                s -> assertThat(s).contains("суток"),
                s -> assertThat(s).contains("час"),
                s -> assertThat(s).contains("Срок выплаты истёк"));
        assertThat(db.queryForObject("select status from wallet_transaction where public_id = 'ABC12345'",
                String.class)).isEqualTo("PENDING");
    }

    @Test
    void catchesUpOnceAndStopsImmediatelyOnWebsitePayment() {
        when(bot.enabled()).thenReturn(false);
        alerts.tick();
        verifyNoInteractions(client);
        when(bot.enabled()).thenReturn(true);
        alerts.dispatch(at(167 * 3600));
        db.update("update wallet_transaction set status = 'SENT' where public_id = 'ABC12345'");
        alerts.dispatch(at(168 * 3600));
        verify(client).sendMessage(eq(101L), contains("час"), any(), isNull());
        verifyNoMoreInteractions(client);
    }

    @Test
    void failedDeliveryIsRetriedWithBackoffAndOnlyForAffectedChat() {
        user("SUPER_ADMIN", 103, true);
        when(client.sendMessage(eq(101L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(403, "bot blocked")).thenReturn(null);
        alerts.dispatch(at(0));
        alerts.dispatch(at(3599));
        verify(client).sendMessage(eq(101L), anyString(), any(), isNull());
        alerts.dispatch(at(3600));
        alerts.dispatch(at(7200));
        verify(client, times(2)).sendMessage(eq(101L), anyString(), any(), isNull());
        verify(client).sendMessage(eq(103L), anyString(), any(), isNull());
    }

    @Test
    void ignoresOtherOperationsAndRechecksChatOnRetry() {
        db.update("update wallet_transaction set type = 'WITHDRAWAL' where public_id = 'ABC12345'");
        alerts.dispatch(at(0));
        verifyNoInteractions(client);
        db.update("update wallet_transaction set type = 'PAYOUT' where public_id = 'ABC12345'");
        when(client.sendMessage(eq(101L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(503, "not available"));
        alerts.dispatch(at(10));
        db.update("update studio_profile set telegram_id = 104, telegram_linked_at = now() where user_id = ?", manager);
        alerts.dispatch(at(40));
        alerts.dispatch(at(70));
        verify(client).sendMessage(eq(101L), anyString(), any(), isNull());
        verify(client).sendMessage(eq(104L), anyString(), any(), isNull());
    }

    @Test
    void otherInstanceSkipsDeliveryInProgressAndCanRecoverAnExpiredLease() {
        var other = new PayoutAlerts(JdbcClient.create(db), bot);
        when(client.sendMessage(eq(101L), anyString(), any(), isNull())).thenAnswer(call -> {
            other.dispatch(at(1));
            return null;
        });
        alerts.dispatch(at(0));
        verify(client).sendMessage(eq(101L), anyString(), any(), isNull());

        // Эмулируем падение процесса после захвата следующего уведомления.
        db.update("update payout_alert set stage = 1, lease = gen_random_uuid(), retry_at = ?",
                Timestamp.from(at(144 * 3600 + 180).instant()));
        other.dispatch(at(144 * 3600 + 179));
        verifyNoMoreInteractions(client);
        other.dispatch(at(144 * 3600 + 180));
        verify(client).sendMessage(eq(101L), contains("суток"), any(), isNull());
    }

    private static <T> T restricted(T sender, String chats) {
        var env = new MockEnvironment().withProperty("offer.delivery.test-chats", chats);
        env.setActiveProfiles("offer-test");
        ReflectionTestUtils.setField(sender, "guard", new DeliveryGuard(env));
        return sender;
    }

    @Test
    void testProfileFiltersStoredPayoutsBeforeClaimAndKeepsUnknownAckAcrossRestart() {
        user("SUPER_ADMIN", 103, true);
        restricted(alerts, "").dispatch(at(0));
        assertThat(db.queryForObject("select count(*) from payout_alert", Integer.class)).isZero();
        when(client.sendMessage(eq(103L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(0, "unknown"));
        restricted(alerts, "103").dispatch(at(0));
        restricted(new PayoutAlerts(JdbcClient.create(db), bot), "103").dispatch(at(3600));
        verify(client).sendMessage(eq(103L), contains("ABC12345"), any(), isNull());
        verifyNoMoreInteractions(client);
        assertThat(db.queryForList("select telegram_id from payout_alert", Long.class)).containsExactly(103L);
        assertThat(db.queryForObject("""
                select lease is not null and retry_at = 'infinity' and attempts = 1 from payout_alert
                """, Boolean.class)).isTrue();
    }

    @Test
    void testProfileExplicitRefusalCanBeRetriedForApprovedChat() {
        user("SUPER_ADMIN", 103, true);
        when(client.sendMessage(eq(101L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(429, "refused")).thenReturn(null);
        restricted(alerts, "101").dispatch(at(0));
        alerts.dispatch(at(59));
        alerts.dispatch(at(60));
        verify(client, times(2)).sendMessage(eq(101L), anyString(), any(), isNull());
        verifyNoMoreInteractions(client);
        assertThat(db.queryForObject("select lease is null and retry_at is null and attempts = 2 from payout_alert",
                Boolean.class)).isTrue();
    }

    @Test
    void testTrialPayoutLeavesOtherRecipientsUntouchedAndUncertainDeliveryUnacknowledged() {
        long admin = user("ADMIN", 103, true);
        db.update("""
                insert into payout_trial(public_id, tester_id, network, amount, commission, fee)
                values ('TEST1', ?, 'TON', 15000, 1000, 500), ('TEST2', ?, 'TON', 15000, 1000, 500)
                """, manager, admin);
        when(client.sendMessage(eq(103L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(0, "unknown"));
        restricted(new PayoutTrialAlerts(db, bot), "").dispatch();
        restricted(new PayoutTrialAlerts(db, bot), "103").dispatch();
        restricted(new PayoutTrialAlerts(db, bot), "103").dispatch();
        verify(client).sendMessage(eq(103L), contains("TEST2"), any(), isNull());
        verifyNoMoreInteractions(client);
        assertThat(db.queryForObject("select notified = -1 and retry_at <= now() from payout_trial where tester_id = ?",
                Boolean.class, manager)).isTrue();
        assertThat(db.queryForObject("select notified = -1 and retry_at = 'infinity' from payout_trial where tester_id = ?",
                Boolean.class, admin)).isTrue();
    }

    @Test
    void testDigestCatchUpRechecksChatAndOnlyMarksConfirmedDelivery() {
        long admin = user("ADMIN", 103, true);
        long boss = user("SUPER_ADMIN", 104, true);
        long other = user("ADMIN", 105, true);
        db.update("""
                insert into moderation_digest(user_id, id, telegram_id, recipient, confirmed_at)
                values (?, gen_random_uuid(), 103, 'demo1', ?), (?, gen_random_uuid(), 104, 'demo2', ?),
                       (?, gen_random_uuid(), 105, 'demo3', ?)
                """, admin, Timestamp.from(CREATED), boss, Timestamp.from(CREATED), other, Timestamp.from(CREATED));
        var subs = new DigestRepository(JdbcClient.create(db));
        var analytics = mock(VideoAnalyticsService.class);
        var traffic = mock(TrafficLinkService.class);
        var refs = mock(ReferralAnalytics.class);
        when(analytics.summary(any(), any(), any())).thenReturn(new VideoAnalyticsDTO(null, null, "Europe/Moscow",
                SeriesStep.DAY, 0, 0, 0, 0, VideoAnalyticsDTO.VideoMetrics.ZERO, List.of(), List.of(), List.of()));
        var counts = new ReferralAnalyticsDTO.Counts(0, 0, 0, 0, ReferralAnalyticsDTO.Money.of(0, 0));
        when(refs.summary(any(), any())).thenReturn(new ReferralAnalyticsDTO(null, CREATED, counts,
                List.of(), List.of(), List.of(), null));
        var digest = new ModerationDigest(bot, subs, analytics, traffic, refs);
        var now = Instant.parse("2026-03-27T10:00:00Z");
        restricted(digest, "").dispatch(now);
        verifyNoInteractions(analytics, client);
        when(client.sendMessage(eq(105L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(0, "unknown"));
        restricted(digest, "104,105").dispatch(now);
        restricted(new ModerationDigest(bot, subs, analytics, traffic, refs), "104,105").dispatch(now.plusSeconds(600));
        verify(client).sendMessage(eq(104L), anyString(), any(), isNull());
        verify(client).sendMessage(eq(105L), anyString(), any(), isNull());
        verifyNoMoreInteractions(client);
        assertThat(db.queryForObject("select attempts=0 and report_day is null from moderation_digest where telegram_id=103",
                Boolean.class)).isTrue();
        assertThat(db.queryForObject("select attempts=1 and retry_at is null from moderation_digest where telegram_id=104",
                Boolean.class)).isTrue();
        assertThat(db.queryForObject("select attempts=1 and retry_at='infinity' from moderation_digest where telegram_id=105",
                Boolean.class)).isTrue();
    }

    private static long user(String role, long chat, boolean linked) {
        Long id = db.queryForObject("""
                insert into users(username, name, role, verified_at)
                values (?, 'Test', ?, now()) returning id
                """, Long.class, "alerts-" + chat, role);
        db.update("""
                insert into studio_profile(user_id, telegram_id, telegram_linked_at)
                values (?, ?, case when ? then now() end)
                """, id, chat, linked);
        return id;
    }

    private static Clock at(long seconds) {
        return Clock.fixed(CREATED.plusSeconds(seconds), ZoneOffset.UTC);
    }
}
