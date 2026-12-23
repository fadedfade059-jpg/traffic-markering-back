package ru.trafficmarkering.service.moderation;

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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PayoutAlertsTest {

    private static final Instant CREATED = Instant.parse("2026-03-26T22:15:00Z");
    private static final Instant SATURDAY = Instant.parse("2026-03-28T07:00:00Z");
    private static EmbeddedPostgres database;
    private static JdbcTemplate db;
    private final ModerationTelegram bot = mock(ModerationTelegram.class);
    private final TelegramClient client = mock(TelegramClient.class);
    private PayoutAlerts alerts;
    private long manager;
    private long owner;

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
        db.update("delete from transfer where claimed_by in (select id from users where username like 'alerts-%')");
        db.update("delete from users where username like 'alerts-%'");
        when(bot.enabled()).thenReturn(true);
        when(bot.client()).thenReturn(client);
        alerts = new PayoutAlerts(JdbcClient.create(db), bot);
        manager = user("FINANCE_MANAGER", 101, true);
        owner = user("CREATOR", 102, true);
        payout(db, owner, "ABC12345", CREATED, "TRC20", 10_000, 1_000, 550);
    }

    private static long payout(JdbcTemplate db, long owner, String code, Instant created, String network,
                               long gross, long fee, long networkFee) {
        Long wallet = db.queryForObject("""
                insert into wallet(user_id) values (?) on conflict(user_id) do update set user_id=excluded.user_id returning id
                """, Long.class, owner);
        Long transaction = db.queryForObject("""
                insert into wallet_transaction(wallet_id, type, status, public_id, amount_kopecks, balance_after_kopecks, created_at)
                values (?, 'PAYOUT', 'PENDING', ?, ?, 0, ?) returning id
                """, Long.class, wallet, code, -gross, Timestamp.from(created));
        db.update("""
                insert into transfer(transaction_id, tron_address, commission_kopecks, network, network_fee_kopecks)
                values (?, 'private-wallet', ?, ?, ?)
                """, transaction, fee, network, networkFee);
        return transaction;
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
                "27.03.2026 01:15 МСК", "30.03.2026 01:15 МСК").doesNotContain("private-wallet");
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
    void newNoticeUsesSubmissionEvenIfApprovalWasMuchEarlier() {
        db.update("update transfer set payout_approved_at = ?", Timestamp.from(CREATED.minusSeconds(144 * 3600)));
        alerts.dispatch(at(0));
        alerts.dispatch(at(23 * 3600L));
        alerts.dispatch(at(24 * 3600L));
        var text = ArgumentCaptor.forClass(String.class);
        verify(client).sendMessage(eq(101L), text.capture(), any(), isNull());
        assertThat(text.getValue()).contains("Новая заявка", "Подана: 27.03.2026", "Срок: 30.03.2026")
                .doesNotContain("21.03.2026", "напоминание");
    }

    @Test
    void noIndividualRemindersAtOldOrNewDeadlineThresholds() {
        for (long hours : new long[]{0, 48, 71, 72, 144, 167, 168}) {
            if (hours > 0) {
                alerts.dispatch(at(hours * 3600 - 1));
            }
            alerts.dispatch(at(hours * 3600));
            alerts.dispatch(at(hours * 3600 + 1));
        }
        alerts.dispatch(at(240 * 3600));
        var text = ArgumentCaptor.forClass(String.class);
        verify(client).sendMessage(eq(101L), text.capture(), any(), isNull());
        assertThat(text.getValue()).contains("Новая заявка");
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
        verify(client).sendMessage(eq(101L), contains("Новая заявка"), any(), isNull());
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
    void otherInstanceSkipsDeliveryInProgressAndCanRecoverAnExpiredLegacyLease() {
        var other = new PayoutAlerts(JdbcClient.create(db), bot);
        when(client.sendMessage(eq(101L), anyString(), any(), isNull())).thenAnswer(call -> {
            other.dispatch(at(1));
            return null;
        });
        alerts.dispatch(at(0));
        verify(client).sendMessage(eq(101L), anyString(), any(), isNull());

        long tx = payout(db, owner, "EXPIRED1", CREATED.plusSeconds(5), "TON", 5_000, 500, 350);
        db.update("""
                insert into payout_alert(transaction_id, user_id, telegram_id, stage, attempts, lease, retry_at)
                values (?, ?, 101, 0, 1, gen_random_uuid(), ?)
                """, tx, manager, Timestamp.from(at(180).instant()));
        other.dispatch(at(179));
        verifyNoMoreInteractions(client);
        other.dispatch(at(180));
        verify(client).sendMessage(eq(101L), contains("EXPIRED1"), any(), isNull());
    }

    @Test
    void dailySummaryIncludesClaimedAndUnclaimedRealRequestsAtNetAndUsesMoscowWeekends() {
        long late = payout(db, owner, "LATE0001", SATURDAY.minus(Duration.ofHours(72)), "TON", 5_000, 500, 350);
        payout(db, owner, "DUEIN24H", SATURDAY.minus(Duration.ofHours(48)), "BEP20", 4_000, 400, 300);
        payout(db, owner, "DUEIN01H", SATURDAY.minus(Duration.ofHours(71)), "TON", 7_000, 700, 350);
        payout(db, owner, "SENT0001", CREATED, "TON", 99_000, 900, 350);
        payout(db, owner, "OTHER001", CREATED, "TON", 88_000, 800, 350);
        db.update("update wallet_transaction set status='SENT' where public_id='SENT0001'");
        db.update("update wallet_transaction set type='WITHDRAWAL' where public_id='OTHER001'");
        db.update("update transfer set claimed_by=?, claimed_at=now() where transaction_id=?", manager, late);
        db.update("update transfer set payout_approved_at=?", Timestamp.from(CREATED.minus(Duration.ofDays(10))));
        db.update("""
                insert into payout_trial(public_id, tester_id, network, amount, commission, fee)
                values ('TEST-ABC', ?, 'TON', 100000, 500, 350)
                """, manager);
        alerts.dispatchDaily(morning(-1));
        alerts.dispatchDaily(morning(600));
        verifyNoInteractions(client);
        alerts.dispatchDaily(morning(0));
        new PayoutAlerts(JdbcClient.create(db), bot).dispatchDaily(morning(599));
        var text = ArgumentCaptor.forClass(String.class);
        var buttons = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(101L), text.capture(), buttons.capture(), isNull());
        assertThat(text.getValue()).contains("Утренняя сводка", "В очереди · 4 · <b>218,50 USDT",
                "TON · 101,00 USDT", "TRC20 · 84,50 USDT", "BEP20 · 33,00 USDT",
                "Просрочено · 1 · 41,50 USDT", "В ближайшие 24 часа · 2 · 92,50 USDT",
                "Ближайший срок · 28.03.2026 11:00 МСК", "/payouts")
                .doesNotContain("private-wallet", "ABC12345", "TEST-ABC", "alerts-");
        assertThat(buttons.getValue().toString()).contains("pay:list:0").doesNotContain("pay:view:");
        clearInvocations(client);
        db.update("update wallet_transaction set status='SENT' where public_id <> 'ABC12345'");
        alerts.dispatchDaily(morning(86400 + 125)); // Воскресенье, бот запущен с опозданием.
        verify(client).sendMessage(eq(101L), contains("В очереди · 1 · <b>84,50 USDT"), any(), isNull());
        db.update("update wallet_transaction set status='CONFIRMED' where public_id='ABC12345'");
        alerts.dispatchDaily(morning(2 * 86400));
        verifyNoMoreInteractions(client);
    }

    @Test
    void reportsArePersonalizedForBothAdminAndOwnerOfLinkedLoginAndNeverEmpty() {
        db.update("update users set role='ADMIN' where id=?", owner);
        long boss = user("SUPER_ADMIN", 103, true);
        user("FINANCE_MANAGER", 104, false);
        user("SUPER_ADMIN", -105, true);
        alerts.dispatchDaily(morning(0));
        verify(client).sendMessage(eq(101L), contains("84,50 USDT"), any(), isNull());
        verify(client).sendMessage(eq(103L), contains("84,50 USDT"), any(), isNull());
        verifyNoMoreInteractions(client);
        clearInvocations(client);
        db.update("insert into payout_chat_binding(user_id, telegram_id) values (?, 102)", manager);
        db.update("update users set role='CREATOR' where id=?", boss);
        alerts.dispatchDaily(morning(86400));
        verifyNoInteractions(client);
        payout(db, user("CREATOR", 106, true), "ANOTHER1", CREATED, "TON", 5_000, 500, 350);
        alerts.dispatchDaily(morning(86430));
        verify(client).sendMessage(eq(102L), contains("В очереди · 1 · <b>41,50 USDT"), any(), isNull());
        verifyNoMoreInteractions(client);
    }

    @Test
    void newBindingGetsOneBacklogAndThenOnlyNewAlerts() {
        payout(db, owner, "EARLIER1", CREATED.minusSeconds(120), "TON", 5_000, 500, 350);
        db.update("update studio_profile set telegram_linked_at=? where user_id=?", Timestamp.from(at(10).instant()), manager);
        alerts.dispatch(at(20));
        new PayoutAlerts(JdbcClient.create(db), bot).dispatch(at(30));
        verify(client).sendMessage(eq(101L), contains("Без уведомления · 2 · <b>126,00 USDT"), any(), isNull());
        payout(db, owner, "NEW00001", CREATED.plusSeconds(60), "BEP20", 4_000, 400, 300);
        alerts.dispatch(at(61));
        verify(client).sendMessage(eq(101L), contains("NEW00001"), any(), isNull());
        db.update("update studio_profile set telegram_linked_at=?, telegram_id=111 where user_id=?",
                Timestamp.from(at(70).instant()), manager);
        alerts.dispatch(at(80));
        verifyNoMoreInteractions(client);
    }

    @Test
    void bindingAtTenGetsTheDailyOnlyAndTwoInstancesCannotDispatchItTwice() {
        db.update("update studio_profile set telegram_linked_at=? where user_id=?", Timestamp.from(SATURDAY), manager);
        var other = new PayoutAlerts(JdbcClient.create(db), bot);
        when(client.sendMessage(eq(101L), anyString(), any(), isNull())).thenAnswer(call -> {
            other.dispatchDaily(morning(2));
            return null;
        });
        alerts.dispatch(morning(0));
        alerts.dispatchDaily(morning(1));
        other.dispatch(morning(599));
        other.dispatch(morning(600));
        other.dispatchDaily(morning(601));
        verify(client).sendMessage(eq(101L), contains("Утренняя сводка"), any(), isNull());
        verifyNoMoreInteractions(client);
    }

    @Test
    void rejectedReportRechecksQueueAndBindingButUnknownOutcomeNeverRepeats() {
        user("ADMIN", 103, true);
        user("ADMIN", 104, true);
        when(client.sendMessage(eq(101L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(503, "not available")).thenReturn(null);
        when(client.sendMessage(eq(103L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(0, "response lost"));
        when(client.sendMessage(eq(104L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(503, "not available"));
        alerts.dispatchDaily(morning(0));
        db.update("update studio_profile set telegram_linked_at=null where telegram_id=104");
        db.update("update wallet_transaction set status='SENT' where public_id='ABC12345'");
        payout(db, owner, "OTHER002", CREATED, "TON", 5_000, 500, 350);
        var restarted = new PayoutAlerts(JdbcClient.create(db), bot);
        restarted.dispatchDaily(morning(59));
        restarted.dispatchDaily(morning(60));
        restarted.dispatchDaily(morning(599));
        verify(client).sendMessage(eq(101L), contains("84,50 USDT"), any(), isNull());
        verify(client).sendMessage(eq(101L), contains("41,50 USDT"), any(), isNull());
        verify(client).sendMessage(eq(103L), contains("84,50 USDT"), any(), isNull());
        verify(client).sendMessage(eq(104L), contains("84,50 USDT"), any(), isNull());
        verifyNoMoreInteractions(client);
    }

    @Test
    void unknownInitialOutcomeCannotRepeatEvenAfterRestart() {
        when(client.sendMessage(eq(101L), anyString(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(0, "response lost"));
        alerts.dispatch(at(0));
        new PayoutAlerts(JdbcClient.create(db), bot).dispatch(at(7200));
        verify(client).sendMessage(eq(101L), contains("Новая заявка"), any(), isNull());
        verifyNoMoreInteractions(client);
    }

    @Test
    void upgradeDoesNotResendOldPayoutsToExistingChatsOrChangeTheMoney() throws IOException {
        try (var postgres = EmbeddedPostgres.builder().start()) {
            var source = postgres.getPostgresDatabase();
            Flyway.configure().dataSource(source).target("77").load().migrate();
            var old = new JdbcTemplate(source);
            long finance = user(old, "FINANCE_MANAGER", 111, true);
            long creator = user(old, "CREATOR", 112, true);
            payout(old, creator, "BEFORE01", CREATED, "TRC20", 10_000, 1_000, 550);
            var before = old.queryForMap("select * from wallet_transaction where public_id='BEFORE01'");
            var flyway = Flyway.configure().dataSource(source).load();
            flyway.migrate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            var updated = new PayoutAlerts(JdbcClient.create(old), bot);
            updated.dispatch(at(1));
            updated.dispatchDaily(at(1));
            verifyNoInteractions(client);
            assertThat(old.queryForMap("select * from wallet_transaction where public_id='BEFORE01'")).isEqualTo(before);
            assertThat(old.queryForObject("select payout_window_hours from transfer", Integer.class)).isEqualTo(72);
            assertThat(old.queryForObject("select telegram_id from payout_chat where user_id=?", Long.class, finance))
                    .isEqualTo(111L);
            payout(old, creator, "AFTER001", CREATED.plusSeconds(10), "TON", 5_000, 500, 350);
            updated.dispatch(at(12));
            verify(client).sendMessage(eq(111L), contains("AFTER001"), any(), isNull());
            updated.dispatchDaily(morning(0));
            verify(client).sendMessage(eq(111L), contains("В очереди · 2 · <b>126,00 USDT"), any(), isNull());
            verifyNoMoreInteractions(client);
        }
    }

    private static Clock morning(long seconds) {
        return Clock.fixed(SATURDAY.plusSeconds(seconds), ZoneOffset.UTC);
    }

    private static long user(String role, long chat, boolean linked) {
        return user(db, role, chat, linked);
    }

    private static long user(JdbcTemplate db, String role, long chat, boolean linked) {
        Long id = db.queryForObject("""
                insert into users(username, name, role, verified_at)
                values (?, 'Test', ?, now()) returning id
                """, Long.class, "alerts-" + chat, role);
        db.update("""
                insert into studio_profile(user_id, telegram_id, telegram_linked_at)
                values (?, ?, ?)
                """, id, chat, linked ? Timestamp.from(CREATED.minus(Duration.ofDays(10))) : null);
        return id;
    }

    private static Clock at(long seconds) {
        return Clock.fixed(CREATED.plusSeconds(seconds), ZoneOffset.UTC);
    }
}
