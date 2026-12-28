package ru.trafficmarkering.service.moderation;

import ru.trafficmarkering.service.delivery.DeliveryGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/** Уведомления о выплатах в личные чаты финансовых менеджеров и администраторов. */
@Service
@Slf4j
@RequiredArgsConstructor
public class PayoutAlerts {
    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryGuard guard = DeliveryGuard.standard();


    private static final DateTimeFormatter MOSCOW = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
            .withZone(ZoneId.of("Europe/Moscow"));

    // Выбор и захват одной доставки атомарны. Каждая следующая отправка заново проверяет
    // статус заявки, роль и текущую привязку. После простоя нужна лишь актуальная стадия.
    private static final String CLAIM = """
            with pending as (
                select w.id as transaction_id, a.user_id as creator_id, w.public_id, w.created_at, t.payout_approved_at, t.network,
                       abs(w.amount_kopecks) as gross, t.commission_kopecks, t.network_fee_kopecks,
                       case when coalesce(t.payout_approved_at, w.created_at) + interval '168 hours' <= :now then 3
                            when coalesce(t.payout_approved_at, w.created_at) + interval '167 hours' <= :now then 2
                            when coalesce(t.payout_approved_at, w.created_at) + interval '144 hours' <= :now then 1
                            else 0 end as stage
                from wallet_transaction w join transfer t on t.transaction_id = w.id join wallet a on a.id = w.wallet_id
                where w.type = 'PAYOUT' and w.status = 'PENDING'
            ), candidate as (
                select p.*, sp.user_id, sp.telegram_id
                from pending p cross join payout_chat sp join users u on u.id = sp.user_id
                left join payout_alert a on a.transaction_id = p.transaction_id and a.user_id = sp.user_id
                where sp.telegram_id > 0 and sp.telegram_linked_at is not null
                  %s
                  and sp.login_owner is distinct from p.creator_id
                  and (u.role in ('FINANCE_MANAGER', 'SUPER_ADMIN') or (u.role = 'ADMIN' and u.id <> p.creator_id))
                  and (a.stage is null or a.retry_at <= :now
                       or (a.lease is null and (a.stage < p.stage or a.telegram_id <> sp.telegram_id)))
                order by p.created_at, p.transaction_id, sp.user_id
                limit 1
            ), claimed as (
                insert into payout_alert as a (transaction_id, user_id, telegram_id, stage, attempts, lease, retry_at)
                select transaction_id, user_id, telegram_id, stage, 1, :lease,
                       case when :restricted then 'infinity'::timestamptz else :leaseUntil end from candidate
                on conflict (transaction_id, user_id) do update
                set telegram_id = excluded.telegram_id, stage = excluded.stage,
                    attempts = case when a.stage = excluded.stage and a.telegram_id = excluded.telegram_id
                                    then a.attempts + 1 else 1 end,
                    lease = excluded.lease, retry_at = excluded.retry_at
                where a.retry_at <= :now
                   or (a.lease is null and (a.stage < excluded.stage or a.telegram_id <> excluded.telegram_id))
                returning attempts
            )
            select * from candidate cross join claimed
            """;

    private final JdbcClient jdbc;
    private final ModerationTelegram telegram;
    private final AtomicBoolean running = new AtomicBoolean();

    @Async
    @Scheduled(fixedDelay = 30_000, initialDelayString = "${moderation.initial-delay-ms:30000}")
    public void tick() {
        dispatch(Clock.systemUTC());
    }

    void dispatch(Clock clock) {
        if (!telegram.enabled() || (guard.restricted() && guard.chats().isEmpty()) || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            for (int i = 0; i < 50; i++) {
                UUID lease = UUID.randomUUID();
                Instant now = clock.instant();
                // In test mode claim only approved destinations. Unknown ACK keeps the lease across restarts.
                var query = jdbc.sql(CLAIM.formatted(guard.restricted() ? "and sp.telegram_id in (:testChats)" : ""))
                        .param("restricted", guard.restricted());
                if (guard.restricted()) query.param("testChats", guard.chats());
                Alert alert = query
                        .param("now", Timestamp.from(now))
                        .param("lease", lease)
                        .param("leaseUntil", Timestamp.from(now.plus(Duration.ofMinutes(3))))
                        .query((rs, row) -> new Alert(rs.getLong("transaction_id"), rs.getLong("user_id"),
                                rs.getLong("telegram_id"), rs.getString("public_id"), rs.getString("network"),
                                Transfer.payoutNetKopecks(rs.getLong("gross"), rs.getLong("commission_kopecks"),
                                        rs.getLong("network_fee_kopecks")), rs.getTimestamp("created_at").toInstant(),
                                rs.getTimestamp("payout_approved_at") == null ? null : rs.getTimestamp("payout_approved_at").toInstant(),
                                rs.getInt("stage"), rs.getInt("attempts")))
                        .optional().orElse(null);
                if (alert == null) {
                    break;
                }
                // Запрос Telegram выполняется уже после коммита захвата, без блокировок БД.
                Timestamp retry = null;
                try {
                    guard.requireChat(alert.chat());
                    telegram.client().sendMessage(alert.chat(), alert.text(), keyboard(List.of(
                            List.of(button("Открыть заявку", "pay:view:" + alert.publicId())),
                            List.of(button("Все выплаты", "pay:list:0")))), null);
                } catch (RuntimeException e) {
                    int code = e instanceof TelegramException te ? te.getCode() : 0;
                    if (guard.restricted() && code <= 0) {
                        log.warn("Выплаты: результат отправки неизвестен, требуется ручная проверка.");
                        continue;
                    }
                    long minutes = code == 403 || code == 400 ? 60 : Math.min(60, 1L << Math.min(6, alert.attempts() - 1));
                    retry = Timestamp.from(clock.instant().plus(Duration.ofMinutes(minutes)));
                    log.warn("Выплаты: уведомление {} не доставлено (код {}), повтор через {} мин.",
                            alert.publicId(), code, minutes);
                }
                jdbc.sql("""
                        update payout_alert set lease = null, retry_at = :retry
                        where transaction_id = :tx and user_id = :user and lease = :lease
                        """)
                        .param("retry", retry, java.sql.Types.TIMESTAMP)
                        .param("tx", alert.transactionId()).param("user", alert.userId())
                        .param("lease", lease).update();
            }
        } finally {
            running.set(false);
        }
    }

    record Alert(long transactionId, long userId, long chat, String publicId, String network,
                         long net, Instant created, Instant approved, int stage, int attempts) {
        String text() {
            String title = switch (stage) {
                case 0 -> "Новая заявка на выплату";
                case 1 -> "До срока выплаты осталось не больше суток";
                case 2 -> "До срока выплаты остался час или меньше";
                default -> "Срок выплаты истёк";
            };
            return "<b>" + title + "</b> · <code>" + escape(publicId) + "</code>"
                    + "\nК переводу: <b>" + MoneyUtil.kopecksToString(net).replace('.', ',') + " USDT</b> · " + escape(network)
                    + "\nПодана: " + MOSCOW.format(created) + " МСК"
                    + (approved == null ? "" : "\nОдобрение ролика: " + MOSCOW.format(approved) + " МСК")
                    + "\nСрок: " + MOSCOW.format((approved == null ? created : approved).plus(Duration.ofDays(7))) + " МСК";
        }
    }
}
