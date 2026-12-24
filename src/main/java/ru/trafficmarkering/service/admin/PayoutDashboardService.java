package ru.trafficmarkering.service.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.dto.admin.PayoutDashboardDTO;
import ru.trafficmarkering.dto.admin.PayoutDashboardDTO.*;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.PayoutTiming;
import ru.trafficmarkering.service.auth.CurrentUserService;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class PayoutDashboardService {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private final CurrentUserService currentUser;
    private final JdbcTemplate db;
    private final PayoutForecast forecast;

    public PayoutDashboardDTO dashboard(Integer days) {
        long user = currentUser.require(Role.SUPER_ADMIN).getId();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant from = AnalyticsPeriod.start(days, now);
        Timestamp since = Timestamp.from(from == null ? Instant.EPOCH : from);
        var balances = forecast.at(now);
        // Дата зачисления на кошелёк креатора не зависит от того, когда он подал заявку на вывод.
        Long referralEarned = db.queryForObject("""
                select coalesce(sum(c.amount_kopecks), 0)
                from wallet_transaction c join wallet w on w.id = c.wallet_id join users u on u.id = w.user_id
                where u.role = 'CREATOR' and c.type = 'REFERRAL_REWARD' and c.status = 'DONE'
                  and c.amount_kopecks > 0 and c.created_at between ? and ?
                """, Long.class, since, Timestamp.from(now));
        var chats = db.queryForObject("""
                select count(*) as total, coalesce(bool_or(pc.user_id = ?), false) as mine
                from payout_chat pc join users u on u.id = pc.user_id
                where pc.telegram_id > 0 and pc.telegram_linked_at is not null
                  and u.role in ('FINANCE_MANAGER', 'SUPER_ADMIN', 'ADMIN')
                """, (rs, i) -> new Chats(rs.getInt("total"), rs.getBoolean("mine")), user);
        Map<String, Bucket> cohort = new HashMap<>();
        Map<LocalDate, Bucket> due = new TreeMap<>();
        List<Request> urgent = new ArrayList<>();
        Bucket all = new Bucket(), pending = new Bucket(), overdue = new Bucket(), withinDay = new Bucket(), sent = new Bucket();
        // Сначала сводим источники до одной строки на выплату. Пропуски не меняют число и суммы заявок.
        db.query("""
                with payouts as (
                    select w.id, w.wallet_id, w.amount_kopecks, w.public_id, w.status, w.created_at,
                           abs(w.amount_kopecks) as gross, t.commission_kopecks, t.network_fee_kopecks,
                           t.payout_approved_at, t.claimed_by is not null as claimed, %s as deadline
                    from wallet_transaction w join transfer t on t.transaction_id = w.id
                    where w.type = 'PAYOUT' and w.created_at <= ?
                      and (w.status in ('PENDING','SENT') or w.created_at >= ?)
                ), funding as (
                    select p.id,
                           case when sum(f.amount_kopecks) = -p.amount_kopecks
                                 and bool_and(c.wallet_id = p.wallet_id and f.amount_kopecks <= c.amount_kopecks
                                     and ((c.type in ('EARNING','ADMIN_CREDIT','REFERRAL_REWARD') and c.status = 'DONE')
                                       or (c.type = 'TOP_UP' and c.status = 'CONFIRMED')))
                                then coalesce(sum(f.amount_kopecks) filter (where c.type = 'REFERRAL_REWARD'), 0)::bigint
                           end as referral
                    from payouts p join payout_funding f on f.payout_id = p.id
                    join wallet_transaction c on c.id = f.credit_id
                    group by p.id, p.amount_kopecks
                )
                select p.*, f.referral from payouts p left join funding f on f.id = p.id
                order by p.deadline, p.id
                """.formatted(PayoutTiming.DUE_SQL), rs -> {
            String state = rs.getString("status");
            long gross = rs.getLong("gross");
            Long referral = rs.getObject("referral", Long.class);
            long net = Transfer.payoutNetKopecks(gross, rs.getLong("commission_kopecks"), rs.getLong("network_fee_kopecks"));
            Instant created = rs.getTimestamp("created_at").toInstant();
            if (from == null || !created.isBefore(from)) {
                all.add(gross, net, referral);
                String group = switch (state) {
                    case "PENDING", "SENT", "CONFIRMED", "REJECTED", "CANCELLED" -> state;
                    default -> "OTHER";
                };
                cohort.computeIfAbsent(group, k -> new Bucket()).add(gross, net, referral);
            }
            if ("SENT".equals(state)) sent.add(gross, net, referral);
            if (!"PENDING".equals(state)) return;
            pending.add(gross, net, referral);
            Timestamp origin = rs.getTimestamp("payout_approved_at");
            Instant approved = origin == null ? null : origin.toInstant();
            Instant deadline = PayoutTiming.dueFromSubmission(created);
            boolean late = !deadline.isAfter(now);
            if (late) overdue.add(gross, net, referral);
            else if (!deadline.isAfter(now.plus(Duration.ofDays(1)))) withinDay.add(gross, net, referral);
            due.computeIfAbsent(deadline.atZone(MOSCOW).toLocalDate(), k -> new Bucket()).add(gross, net, referral);
            if (urgent.size() < 15) {
                urgent.add(new Request(rs.getString("public_id"), created.toString(), iso(approved), deadline.toString(),
                        gross, net, late, rs.getBoolean("claimed")));
            }
        }, Timestamp.from(now), since);
        return new PayoutDashboardDTO(iso(from), iso(now), balances.holdDays(), balances.minimum(), iso(balances.next()),
                chats.total, chats.mine, balances.wallet(), balances.eligible(), balances.available(), balances.blocked(),
                balances.accrued(), balances.frozen(), balances.unscheduled(), referralEarned, balances.forecast(),
                pending.totals(), overdue.totals(), withinDay.totals(), sent.totals(), all.totals(),
                totals(cohort, "PENDING"), totals(cohort, "SENT"), totals(cohort, "CONFIRMED"), totals(cohort, "CANCELLED"),
                totals(cohort, "REJECTED"), totals(cohort, "OTHER"),
                due.entrySet().stream().map(e -> new Day(e.getKey().toString(), e.getValue().totals())).toList(), urgent);
    }

    private static String iso(Instant value) { return value == null ? null : value.toString(); }
    private record Chats(int total, boolean mine) {}
    private static Totals totals(Map<String, Bucket> data, String key) {
        return data.getOrDefault(key, new Bucket()).totals();
    }
    private static final class Bucket {
        long count, gross, net;
        Long referral = 0L;
        void add(long amount, long transfer, Long fromInvitations) {
            count++;
            gross = Math.addExact(gross, amount);
            net = Math.addExact(net, transfer);
            referral = referral == null || fromInvitations == null ? null : Math.addExact(referral, fromInvitations);
        }
        Totals totals() { return new Totals(count, gross, net, referral); }
    }
}
