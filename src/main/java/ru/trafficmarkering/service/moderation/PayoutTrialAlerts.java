package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.trafficmarkering.model.wallet.PayoutTiming;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;

import java.util.List;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/** Только development: одно уведомление автору пробы, без включения в финансовую сводку. */
@Service
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "RAILWAY_ENVIRONMENT_NAME", havingValue = "development")
class PayoutTrialAlerts {
    private final JdbcTemplate db;
    private final ModerationTelegram telegram;

    @Async
    @Scheduled(fixedDelay = 5000, initialDelayString = "${moderation.initial-delay-ms:10000}")
    public void dispatch() {
        if (!telegram.enabled()) return;
        for (int i = 0; i < 50; i++) {
            var pending = db.query("""
                    with candidate as (
                        select t.public_id, sp.telegram_id
                        from payout_trial t join payout_chat sp on sp.user_id = t.tester_id
                        join users u on u.id = t.tester_id
                        where t.status = 'PENDING' and t.notified < 0 and t.retry_at <= now() and sp.telegram_id > 0
                          and sp.telegram_linked_at is not null and u.role in ('FINANCE_MANAGER','ADMIN','SUPER_ADMIN')
                        order by t.created_at, t.public_id limit 1
                    )
                    update payout_trial t set notified = 0 from candidate c
                    where t.public_id = c.public_id and t.status = 'PENDING' and t.notified < 0 and t.retry_at <= now()
                    returning t.*, c.telegram_id
                    """, (rs, row) -> {
                var created = rs.getTimestamp("created_at").toInstant();
                return new PayoutAlerts.Alert(rs.getLong("telegram_id"), rs.getString("public_id"), rs.getString("network"),
                        Transfer.payoutNetKopecks(rs.getLong("amount"), rs.getLong("commission"), rs.getLong("fee")),
                        created, PayoutTiming.dueFromSubmission(created), false, 1);
            });
            if (pending.isEmpty()) return;
            var alert = pending.getFirst();
            try {
                telegram.client().sendMessage(alert.chat(), "<b>ТЕСТ · деньги не переводить</b>\n" + alert.text(),
                        keyboard(List.of(List.of(button("Открыть заявку", "pay:view:" + alert.publicId())),
                                List.of(button("Тест · просрочено", "pay:expire:" + alert.publicId())),
                                List.of(button("Все выплаты", "pay:list:0")))), null);
            } catch (RuntimeException error) {
                if (error instanceof TelegramException te && te.getCode() > 0) {
                    db.update("""
                            update payout_trial set notified = -1, retry_at = now() + interval '30 seconds'
                            where public_id = ? and notified = 0 and status = 'PENDING'
                            """, alert.publicId());
                }
                log.warn("Доставка пробного уведомления о выплате не подтверждена");
            }
        }
    }
}
