package ru.trafficmarkering.service.admin;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.dto.admin.PayoutDashboardDTO.Forecast;
import ru.trafficmarkering.it.BusinessTest;
import ru.trafficmarkering.service.admin.PayoutForecast.Snapshot;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Только прогноз на встроенной PostgreSQL. Вся синтетическая история откатывается после каждого теста. */
@Transactional
class PayoutForecastBusinessTest extends BusinessTest {
    private static final Instant NOW = Instant.parse("2035-09-10T20:59:37Z");
    private static final Instant NEXT = Instant.parse("2035-09-10T21:00:00Z");
    private static final Duration HOLD = Duration.ofHours(120);
    private static final Instant APPROVED = NEXT.minus(HOLD);

    @PersistenceContext private EntityManager em;
    @Autowired private Environment environment;
    @Autowired private FraudProperties fraud;
    @Autowired private CommissionProperties commission;
    private final UUID campaign = UUID.randomUUID();
    private PayoutForecast calculator;

    @BeforeEach
    void isolatedMinuteSchedule() {
        // В приложении планировщик по-прежнему выключен. Включаем только локальный экземпляр прогноза.
        assertThat(environment.getRequiredProperty("earnings.approval-cron")).isEqualTo("-");
        calculator = new PayoutForecast(em, jdbc, fraud, commission);
        ReflectionTestUtils.setField(calculator, "enabled", true);
        ReflectionTestUtils.setField(calculator, "cron", "0 * * * * *");
        ReflectionTestUtils.setField(calculator, "zone", "Europe/Moscow");
        ReflectionTestUtils.setField(calculator, "holdDays", 5);
        ReflectionTestUtils.setField(calculator, "minimumUsd", 10L);
        jdbc.update("""
                insert into campaign (id, public_id, customer_id, title, description, rate_per_thousand_kopecks,
                                      budget_kopecks, status, created_at, updated_at)
                values (?, ?, ?, 'Прогноз', 'Тест', 2000, 1000000, 'ACTIVE', now(), now())
                """, campaign, key(), user("CUSTOMER"));
    }

    @Test
    void creditsOnlyTheRemainingAmountAndCountsEachWalletOnceAtItsFirstCrossing() {
        Snapshot before = calculator.at(NOW);
        long ready = creator(1_000, "TRUSTED");
        long near = creator(600, "NEW");
        // В кошельке осталось 1000 после подачи заявки. Сумму выплаты не добавляем и не вычитаем повторно.
        jdbc.update("""
                insert into wallet_transaction(public_id, wallet_id, type, status, amount_kopecks,
                                               balance_after_kopecks, created_at)
                select ?, id, 'PAYOUT', 'PENDING', -1500, 1000, ? from wallet where user_id=?
                """, key(), Timestamp.from(NOW.minusSeconds(60)), ready);
        work(ready, APPROVED.minusSeconds(90), 700, 450, 200);
        work(near, APPROVED.plusSeconds(60), 350, 350, 50);
        // Одобрение на 1 мс позже границы отодвигает эту часть на следующую минуту.
        work(near, APPROVED.plusSeconds(60).plusMillis(1), 500, 300, 100);
        work(near, APPROVED.plusSeconds(180), 150, 150, 0);
        work(near, APPROVED, 900, 900, 900);
        Snapshot after = calculator.at(NOW);
        assertThat(after.holdDays()).isEqualTo(5);
        assertThat(after.next()).isEqualTo(NEXT);
        assertThat(after.minimum()).isEqualTo(1_000);
        assertThat(after.wallet() - before.wallet()).isEqualTo(1_600);
        assertThat(after.eligible() - before.eligible()).isOne();
        assertThat(after.available() - before.available()).isEqualTo(1_000);
        assertThat(after.accrued() - before.accrued()).isEqualTo(900);
        assertThat(after.frozen()).isEqualTo(before.frozen());
        assertThat(after.unscheduled()).isEqualTo(before.unscheduled());
        minute(before, after, NEXT, 250, 0, 0);
        minute(before, after, NEXT.plusSeconds(60), 300, 0, 0);
        minute(before, after, NEXT.plusSeconds(120), 200, 1, 1_100);
        minute(before, after, NEXT.plusSeconds(180), 150, 0, 0);
        assertThat(calculator.at(NOW)).isEqualTo(after);
        assertThat(jdbc.queryForObject("select sum(credited_kopecks) from application where campaign_id=?",
                Long.class, campaign)).isEqualTo(1_250);
        assertThat(jdbc.queryForObject("select count(*) from application_view_snapshot s join application a "
                + "on a.id=s.application_id where a.campaign_id=?", Long.class, campaign)).isEqualTo(5);
    }

    @Test
    void separatesFrozenAndUnscheduledAmountsWithoutInventingAnApprovalOrMeasurement() {
        Snapshot before = calculator.at(NOW);
        long blocked = creator(2_000, "BLOCKED");
        long restricted = creator(100, "RESTRICTED");
        long clean = creator(0, "NEW");
        work(blocked, APPROVED, 500, 500, 0);
        work(restricted, APPROVED, 600, 600, 0);
        UUID suspicious = work(clean, APPROVED, 700, 700, 0);
        jdbc.update("update application set fraud_status='SUSPICIOUS' where id=?", suspicious);
        work(clean, null, 800, 800, 0);
        UUID late = work(clean, APPROVED, 900, 900, 0);
        jdbc.update("update application_view_snapshot set captured_at=? where application_id=?",
                Timestamp.from(APPROVED.plusSeconds(1)), late);
        UUID rejected = work(clean, APPROVED, 100, 100, 0);
        jdbc.update("update application set status='REJECTED' where id=?", rejected);

        Snapshot after = calculator.at(NOW);
        assertThat(after.blocked() - before.blocked()).isEqualTo(2_000);
        assertThat(after.eligible()).isEqualTo(before.eligible());
        assertThat(after.accrued() - before.accrued()).isEqualTo(3_500);
        assertThat(after.frozen() - before.frozen()).isEqualTo(1_800);
        assertThat(after.unscheduled() - before.unscheduled()).isEqualTo(1_700);
        assertThat(after.forecast()).isEqualTo(before.forecast());
    }

    @Test
    void aLaterIncreaseCannotRaiseTheApprovedVolumeButADecreaseStillLimitsCredit() {
        Snapshot before = calculator.at(NOW);
        long user = creator(0, "TRUSTED");
        Instant approval = APPROVED.minus(Duration.ofHours(2));
        UUID growing = work(user, approval, 500, 1_500, 0);
        UUID reduced = work(user, approval, 1_000, 1_000, 0);
        // Оба дополнительных замера уже старше 120 ч. Первый замер всё равно нужен для сверки.
        Timestamp later = Timestamp.from(approval.plus(Duration.ofHours(1)));
        jdbc.update("""
                insert into application_view_snapshot(application_id,captured_at,views,source)
                values (?,?,1500,'MANUAL'), (?,?,300,'MANUAL')
                """, growing, later, reduced, later);
        jdbc.update("update application set views=1500 where id=?", growing);
        jdbc.update("update application set views=300 where id=?", reduced);
        Snapshot after = calculator.at(NOW);
        assertThat(after.accrued() - before.accrued()).isEqualTo(2_500);
        assertThat(after.unscheduled() - before.unscheduled()).isEqualTo(1_700);
        minute(before, after, NEXT, 800, 0, 0);
    }

    @Test
    void snapshotCreditsOnlyTheConfirmedBaseEvenWhenMoreBudgetWasReserved() {
        Snapshot before = calculator.at(NOW);
        long creator = creator(200, "TRUSTED");
        jdbc.update("update campaign set payment_model='SNAPSHOT' where id=?", campaign);
        UUID id = work(creator, APPROVED, 1_000, 1_500, 200);
        jdbc.update("""
                update application a set status='COMPLETED', billing_views=1000, link_bonus_kopecks=500,
                    link_state='VERIFIED', billing_snapshot_id=s.id
                from application_view_snapshot s where s.application_id=a.id and a.id=?
                """, id);
        Snapshot after = calculator.at(NOW);
        assertThat(after.accrued() - before.accrued()).isEqualTo(1_300);
        assertThat(after.unscheduled() - before.unscheduled()).isEqualTo(500);
        minute(before, after, NEXT, 800, 1, 1_000);
    }

    private long user(String role) {
        return jdbc.queryForObject("insert into users(username, name, role, verified_at) "
                + "values (?, 'Прогноз', ?, now()) returning id", Long.class, uniqueEmail("forecast"), role);
    }

    private long creator(long balance, String trust) {
        long user = user("CREATOR");
        jdbc.update("insert into creator_profile(id,user_id,trust_level) values (?,?,?)", UUID.randomUUID(), user, trust);
        jdbc.update("insert into wallet(user_id,balance_kopecks) values (?,?)", user, balance);
        return user;
    }

    private UUID work(long creator, Instant approved, long views, long accrued, long credited) {
        UUID id = UUID.randomUUID();
        // Замер сделан раньше одобрения. Ставка на момент подачи отличается от текущей ставки оффера.
        Timestamp submitted = Timestamp.from(APPROVED.minus(Duration.ofHours(12)));
        jdbc.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_url, video_key,
                    status, views, accrued_kopecks, credited_kopecks, terms_source, base_rate_kopecks,
                    created_at, submitted_at, moderated_at)
                values (?, ?, ?, ?, 'TIKTOK', ?, ?, 'APPROVED', ?, ?, ?, 'SUBMISSION', 1000, ?, ?, ?)
                """, id, key(), campaign, creator, "https://example.invalid/" + id, "forecast:" + id,
                views, accrued, credited, submitted, submitted, approved == null ? null : Timestamp.from(approved));
        jdbc.update("""
                insert into application_view_snapshot(application_id,captured_at,views,source)
                values (?,?,?,'MANUAL')
                """, id, submitted, views);
        return id;
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    // Встроенную базу делят бизнес-тесты. Сравниваем только прирост от собственных данных.
    private static Forecast at(Snapshot snapshot, Instant time) {
        return snapshot.forecast().stream().filter(row -> time.equals(Instant.parse(row.creditAt())))
                .findFirst().orElse(new Forecast(time.toString(), 0, 0, 0));
    }

    private static void minute(Snapshot before, Snapshot after, Instant time, long credit, long count, long balance) {
        Forecast start = at(before, time);
        Forecast end = at(after, time);
        assertThat(end.creditKopecks() - start.creditKopecks()).as("Зачислить в %s", time).isEqualTo(credit);
        assertThat(end.newlyEligible() - start.newlyEligible()).as("Достигли порога в %s", time).isEqualTo(count);
        assertThat(end.newBalanceKopecks() - start.newBalanceKopecks()).as("Их баланс в %s", time).isEqualTo(balance);
    }
}
