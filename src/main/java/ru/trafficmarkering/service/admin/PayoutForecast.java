package ru.trafficmarkering.service.admin;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.dto.admin.PayoutDashboardDTO.Forecast;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.service.earnings.impl.EarningsMaturity;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/** Условный прогноз при неизменных остатках, замерах, ставках и решениях. Никаких записей в кошельки. */
@Component
@RequiredArgsConstructor
class PayoutForecast {
    private final EntityManager em;
    private final JdbcTemplate db;
    private final FraudProperties fraud;
    private final CommissionProperties commission;
    @Value("${earnings.enabled}") private boolean enabled;
    @Value("${earnings.approval-cron}") private String cron;
    @Value("${earnings.zone}") private String zone;
    @Value("${earnings.approval-hold-days:5}") private int holdDays;
    @Value("${earnings.min-payout-usd:10}") private long minimumUsd;

    record Snapshot(int holdDays, long minimum, Instant next, long wallet, long eligible, long available,
                    long blocked, long accrued, long frozen, long unscheduled, List<Forecast> forecast) {}
    private record Account(long user, long balance, TrustLevel level) {}

    Snapshot at(Instant now) {
        long minimum = Math.multiplyExact(minimumUsd, 100L);
        Duration hold = Duration.ofDays(Math.max(0, holdDays));
        Schedule schedule = new Schedule(enabled && !"-".equals(cron) ? CronExpression.parse(cron) : null,
                ZoneId.of(zone), now);
        Map<Long, Account> accounts = new HashMap<>();
        long wallet = 0, available = 0, eligible = 0, blocked = 0;
        var owners = db.query("""
                select u.id, coalesce(w.balance_kopecks, 0) as balance, coalesce(p.trust_level, 'NEW') as trust
                from users u left join wallet w on w.user_id = u.id left join creator_profile p on p.user_id = u.id
                where u.role = 'CREATOR' and (w.balance_kopecks > 0 or exists (
                    select 1 from application a where a.creator_id = u.id and a.status in ('APPROVED','COMPLETED')
                      and a.accrued_kopecks > a.credited_kopecks))
                """, (rs, i) -> new Account(rs.getLong("id"), rs.getLong("balance"), TrustLevel.valueOf(rs.getString("trust"))));
        for (Account account : owners) {
            accounts.put(account.user, account);
            long balance = Math.max(0, account.balance);
            wallet += balance;
            if (account.level.blocksCredit()) {
                blocked += balance;
            } else if (canRequest(balance, minimum)) {
                eligible++;
                available += balance;
            }
        }
        List<Application> works = em.createQuery("""
                select a from Application a join fetch a.creator c join fetch a.campaign left join fetch a.billingSnapshot
                where c.role = ru.trafficmarkering.model.Role.CREATOR and a.accruedKopecks > a.creditedKopecks
                  and a.status in (ru.trafficmarkering.model.application.ApplicationStatus.APPROVED,
                                   ru.trafficmarkering.model.application.ApplicationStatus.COMPLETED)
                """, Application.class).getResultList();
        var history = schedule.next() == null || hold.isZero() || works.isEmpty()
                ? Map.<UUID, List<ApplicationViewSnapshot>>of() : history();
        long accrued = 0, frozen = 0, unscheduled = 0;
        Map<Instant, Map<Long, Long>> changes = new TreeMap<>();
        for (Application work : works) {
            long delta = work.uncreditedKopecks();
            Account account = accounts.get(work.getCreator().getId());
            accrued += delta;
            if (account == null || account.level.blocksCredit() || work.fraudStatus().blocksCredit()
                    || (account.level.requiresManualVerification() && work.fraudStatus() != FraudStatus.VERIFIED)) {
                frozen += delta;
                continue;
            }
            List<ApplicationViewSnapshot> measurements = history.getOrDefault(work.getId(), List.of());
            long expected = 0;
            if (schedule.next() != null) {
                var calculation = new EarningsMaturity(Math.max(0, holdDays), fraud.getNewCreatorMaxPayableViews(),
                        () -> measurements);
                for (Instant credit : checkpoints(schedule, work, hold)) {
                    long target = Math.min(delta, calculation.amount(work, work.getCampaign(), account.level, credit.minus(hold)));
                    if (target > expected) {
                        changes.computeIfAbsent(credit, t -> new HashMap<>()).merge(account.user, target - expected, Long::sum);
                        expected = target;
                    }
                    if (expected >= delta) break;
                }
            }
            unscheduled += delta - expected;
        }
        List<Forecast> forecast = new ArrayList<>();
        for (var period : changes.entrySet()) {
            long credit = 0, newlyEligible = 0, newBalance = 0;
            for (var change : period.getValue().entrySet()) {
                Account owner = accounts.get(change.getKey());
                long amount = change.getValue();
                long after = Math.addExact(owner.balance, amount);
                credit += amount;
                if (!canRequest(owner.balance, minimum) && canRequest(after, minimum)) {
                    newlyEligible++;
                    newBalance += after;
                }
                accounts.put(owner.user, new Account(owner.user, after, owner.level));
            }
            forecast.add(new Forecast(period.getKey().toString(), credit, newlyEligible, newBalance));
        }
        return new Snapshot(Math.max(0, holdDays), minimum, schedule.next(), wallet, eligible, available,
                blocked, accrued, frozen, unscheduled, forecast);
    }

    private boolean canRequest(long balance, long minimum) {
        if (balance < minimum) return false;
        long fee = commission.commissionOf(balance);
        return Arrays.stream(PayoutNetwork.values()).anyMatch(network ->
                Transfer.payoutNetKopecks(balance, fee, network.networkFeeKopecks()) > 0);
    }

    record Schedule(CronExpression cron, ZoneId zone, Instant asOf) {
        Instant next() { return after(asOf); }
        Instant after(Instant time) {
            if (cron == null) return null;
            var point = cron.next(time.atZone(zone));
            return point == null ? null : point.toInstant();
        }
    }

    static Set<Instant> checkpoints(Schedule schedule, Application work,
                                    Duration hold) {
        Set<Instant> times = new TreeSet<>();
        if (schedule.next() == null || work.getModeratedAt() == null) return times;
        Instant approved = work.getModeratedAt().plus(hold);
        Instant first = approved.isAfter(schedule.next()) ? schedule.after(approved.minusNanos(1)) : schedule.next();
        if (first == null) return times;
        times.add(first);
        return times;
    }

    // Из уже сохранённых замеров нужны последний до одобрения и последний для ограничения при списаниях.
    private Map<UUID, List<ApplicationViewSnapshot>> history() {
        Map<UUID, List<ApplicationViewSnapshot>> data = new HashMap<>();
        db.query("""
                select a.id, h.captured_at, h.views from application a
                cross join lateral (
                    (select s.captured_at, s.views, s.id from application_view_snapshot s
                     where s.application_id = a.id and s.captured_at <= a.moderated_at order by s.captured_at desc, s.id desc limit 1)
                    union
                    (select s.captured_at, s.views, s.id from application_view_snapshot s
                     where s.application_id = a.id order by s.captured_at desc, s.id desc limit 1)
                ) h
                where a.status in ('APPROVED','COMPLETED') and a.accrued_kopecks > a.credited_kopecks
                order by a.id, h.captured_at desc, h.id desc
                """, rs -> {
            data.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(
                    ApplicationViewSnapshot.builder().capturedAt(rs.getTimestamp(2).toInstant()).views(rs.getLong(3)).build());
        });
        return data;
    }
}
