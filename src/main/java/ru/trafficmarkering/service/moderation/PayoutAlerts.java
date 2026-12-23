package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.trafficmarkering.model.wallet.PayoutTiming;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;
import ru.trafficmarkering.util.MoneyUtil;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/** Новые выплаты и одна утренняя сводка на каждый доступный личный чат. */
@Service
@Slf4j
@RequiredArgsConstructor
public class PayoutAlerts {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(MOSCOW);

    // Тот же доступ, что у очереди в PayoutDesk. Взятая в работу заявка остаётся в PENDING.
    private static final String VISIBLE = """
            select w.id as transaction_id, w.public_id, w.created_at, t.network, abs(w.amount_kopecks) as gross,
                   t.commission_kopecks, t.network_fee_kopecks, (%s) as due_at,
                   pc.user_id, pc.telegram_id, pc.telegram_linked_at, w.created_at < pc.telegram_linked_at as previous
            from wallet_transaction w join transfer t on t.transaction_id = w.id join wallet a on a.id = w.wallet_id
            cross join payout_chat pc join users u on u.id = pc.user_id
            where w.type = 'PAYOUT' and w.status = 'PENDING' and w.created_at <= :now
              and pc.telegram_id > 0 and pc.telegram_linked_at is not null
              and pc.login_owner is distinct from a.user_id
              and (u.role in ('FINANCE_MANAGER', 'SUPER_ADMIN') or (u.role = 'ADMIN' and u.id <> a.user_id))
            """.formatted(PayoutTiming.DUE_SQL);

    // Одна новая заявка или вся задолженность по уведомлениям на момент подключения.
    // На время утренней сводки догон откладываем: успешная сводка уже включит эти заявки.
    private static final String CLAIM = """
            with eligible as (
                select v.* from (%s) v
                left join payout_alert a on a.transaction_id = v.transaction_id and a.user_id = v.user_id
                where (a.transaction_id is null or a.retry_at <= :now
                       or (a.lease is null and a.retry_at is not null and a.telegram_id <> v.telegram_id))
                  and not exists (select 1 from payout_alert_legacy l where l.transaction_id = v.transaction_id
                    and l.user_id = v.user_id and l.telegram_id = v.telegram_id and l.linked_at = v.telegram_linked_at)
                  and (not v.previous or (not :morning and not exists (
                    select 1 from payout_daily_notice d where d.telegram_id = v.telegram_id and d.user_id = v.user_id
                      and d.linked_at = v.telegram_linked_at and d.retry_at is null)))
            ), recipient as (
                select * from eligible order by previous, created_at, transaction_id, user_id limit 1
            ), claimed as (
                insert into payout_alert as a (transaction_id, user_id, telegram_id, stage, attempts, lease, retry_at)
                select e.transaction_id, e.user_id, e.telegram_id, 0, 1, :lease, null
                from eligible e join recipient r on e.user_id = r.user_id and e.telegram_id = r.telegram_id
                  and (e.transaction_id = r.transaction_id or (e.previous and r.previous))
                order by e.transaction_id
                on conflict (transaction_id, user_id) do update
                set telegram_id = excluded.telegram_id, stage = 0, attempts = a.attempts + 1,
                    lease = excluded.lease, retry_at = null
                where a.retry_at <= :now or (a.lease is null and a.retry_at is not null and a.telegram_id <> excluded.telegram_id)
                returning transaction_id, user_id, attempts
            )
            select e.*, c.attempts from claimed c join eligible e using (transaction_id, user_id)
            """.formatted(VISIBLE);

    // Выбор, проверка всех строк и захват чата выполняются одним запросом, без сетевого ожидания в БД.
    private static final String DAILY = """
            with queue as (%s), candidate as (
                select q.telegram_id, q.user_id, q.telegram_linked_at
                from queue q left join payout_daily_notice d on d.report_date = :day and d.telegram_id = q.telegram_id
                where d.telegram_id is null or d.retry_at <= :now
                order by q.telegram_id limit 1
            ), claimed as (
                insert into payout_daily_notice as d(report_date, telegram_id, user_id, linked_at, lease)
                select :day, telegram_id, user_id, telegram_linked_at, :lease from candidate
                on conflict (report_date, telegram_id) do update set lease = excluded.lease, retry_at = null,
                    user_id = excluded.user_id, linked_at = excluded.linked_at
                where d.retry_at <= :now
                returning telegram_id, user_id
            )
            select q.*, 1 as attempts from claimed c join queue q using (telegram_id, user_id)
            """.formatted(VISIBLE);

    private final JdbcClient jdbc;
    private final ModerationTelegram telegram;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean reporting = new AtomicBoolean();

    @Async
    @Scheduled(fixedDelay = 10_000, initialDelayString = "${moderation.initial-delay-ms:10000}")
    public void tick() {
        dispatch(Clock.systemUTC());
    }

    @Async
    @Scheduled(cron = "*/10 0-9 10 * * *", zone = "Europe/Moscow")
    public void morning() {
        dispatchDaily(Clock.systemUTC());
    }

    void dispatch(Clock clock) {
        send(clock, false, running);
    }

    void dispatchDaily(Clock clock) {
        send(clock, true, reporting);
    }

    private void send(Clock clock, boolean daily, AtomicBoolean busy) {
        if (!telegram.enabled() || !busy.compareAndSet(false, true)) return;
        try {
            for (int i = 0; i < 50; i++) {
                Instant now = clock.instant();
                var local = now.atZone(MOSCOW);
                boolean morning = local.getHour() == 10 && local.getMinute() < 10;
                if (daily && !morning) break;
                UUID lease = UUID.randomUUID();
                var claim = jdbc.sql(daily ? DAILY : CLAIM).param("now", Timestamp.from(now)).param("lease", lease);
                if (daily) claim.param("day", local.toLocalDate());
                else claim.param("morning", morning);
                List<Alert> rows = claim.query((rs, row) -> new Alert(rs.getLong("telegram_id"),
                        rs.getString("public_id"), rs.getString("network"),
                        Transfer.payoutNetKopecks(rs.getLong("gross"), rs.getLong("commission_kopecks"),
                                rs.getLong("network_fee_kopecks")), rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("due_at").toInstant(), rs.getBoolean("previous"), rs.getInt("attempts"))).list();
                if (rows.isEmpty()) break;
                Alert first = rows.getFirst();
                boolean grouped = daily || first.previous();
                String text = grouped ? summary(rows, daily, now) : first.text();
                var buttons = grouped ? List.of(List.of(button("Все выплаты", "pay:list:0"))) : List.of(
                        List.of(button("Открыть заявку", "pay:view:" + first.publicId())),
                        List.of(button("Все выплаты", "pay:list:0")));
                Timestamp retry = null;
                try {
                    telegram.client().sendMessage(first.chat(), text, keyboard(buttons), null);
                } catch (RuntimeException failure) {
                    int code = failure instanceof TelegramException te ? te.getCode() : 0;
                    if (code == 0) {
                        // Запрос мог дойти до Telegram. Сохраняем маркер попытки без автоматического дубля.
                        log.warn("Выплаты: исход отправки неизвестен, повтор отключён");
                        continue;
                    }
                    long minutes = code == 403 || code == 400 ? 60 : Math.min(60, 1L << Math.min(6, first.attempts() - 1));
                    retry = Timestamp.from(clock.instant().plus(Duration.ofMinutes(minutes)));
                    log.warn("Выплаты: Telegram отклонил сообщение, код {}", code);
                }
                // В случае падения после отправки повторов тоже не будет. Сбой одного чата не влияет на другие.
                jdbc.sql(daily ? "update payout_daily_notice set lease = null, retry_at = :retry where lease = :lease"
                                : "update payout_alert set lease = null, retry_at = :retry where lease = :lease")
                        .param("retry", retry, java.sql.Types.TIMESTAMP).param("lease", lease).update();
            }
        } finally {
            busy.set(false);
        }
    }

    record Alert(long chat, String publicId, String network, long net, Instant created, Instant due,
                 boolean previous, int attempts) {
        String text() {
            return "<b>Новая заявка на выплату</b> · <code>" + escape(publicId) + "</code>"
                    + "\nК переводу: <b>" + amount(net) + "</b> · " + escape(network)
                    + "\nПодана: " + DATE.format(created) + " МСК"
                    + "\nСрок: " + DATE.format(due) + " МСК";
        }
    }

    private static String summary(List<Alert> rows, boolean daily, Instant now) {
        Map<String, Long> networks = new TreeMap<>();
        long total = 0, late = 0, urgent = 0;
        int lateCount = 0, urgentCount = 0;
        Instant next = null, oldest = null;
        Instant tomorrow = now.plus(Duration.ofDays(1));
        for (Alert row : rows) {
            total = Math.addExact(total, row.net());
            networks.merge(row.network(), row.net(), Math::addExact);
            if (!row.due().isAfter(now)) {
                lateCount++;
                late = Math.addExact(late, row.net());
                if (oldest == null || row.due().isBefore(oldest)) oldest = row.due();
            } else {
                if (next == null || row.due().isBefore(next)) next = row.due();
                if (!row.due().isAfter(tomorrow)) {
                    urgentCount++;
                    urgent = Math.addExact(urgent, row.net());
                }
            }
        }
        var text = new StringBuilder(daily ? "<b>Утренняя сводка выплат</b>" : "<b>Заявки до подключения чата</b>");
        text.append("\n").append(daily ? "В очереди" : "Без уведомления").append(" · ").append(rows.size())
                .append(" · <b>").append(amount(total)).append("</b>");
        networks.forEach((name, net) -> text.append("\n").append(escape(name)).append(" · ").append(amount(net)));
        text.append("\n\nПросрочено · ").append(lateCount).append(" · ").append(amount(late));
        text.append("\nВ ближайшие 24 часа · ").append(urgentCount).append(" · ").append(amount(urgent));
        if (oldest != null) text.append("\nСамая ранняя просрочка · ").append(DATE.format(oldest)).append(" МСК");
        if (next != null) text.append("\nБлижайший срок · ").append(DATE.format(next)).append(" МСК");
        return text.append("\n\n/payouts").toString();
    }

    private static String amount(long net) {
        return MoneyUtil.kopecksToString(net).replace('.', ',') + " USDT";
    }
}
