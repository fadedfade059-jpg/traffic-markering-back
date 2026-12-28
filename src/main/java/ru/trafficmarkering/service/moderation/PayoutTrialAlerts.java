package ru.trafficmarkering.service.moderation;

import ru.trafficmarkering.service.delivery.DeliveryGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.TelegramException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.trafficmarkering.model.wallet.Transfer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/** В development доставляем пробную карточку только её автору. Пробные часы двигаются кнопками в чате. */
@Service
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "RAILWAY_ENVIRONMENT_NAME", havingValue = "development")
class PayoutTrialAlerts {
    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryGuard guard = DeliveryGuard.standard();

    private final JdbcTemplate db;
    private final ModerationTelegram telegram;

    @Async
    @Scheduled(fixedDelay = 5000, initialDelayString = "${moderation.initial-delay-ms:10000}")
    public void dispatch() {
        if (!telegram.enabled() || (guard.restricted() && guard.chats().isEmpty())) return;
        var query = JdbcClient.create(db).sql("""
                with candidates as (
                    select t.public_id, sp.telegram_id,
                      case when t.approved_at <= now() - interval '168 hours' then 3
                           when t.approved_at <= now() - interval '167 hours' then 2
                           when t.approved_at <= now() - interval '144 hours' then 1 else 0 end as stage
                    from payout_trial t join payout_chat sp on sp.user_id = t.tester_id
                    join users u on u.id = t.tester_id
                    where t.status = 'PENDING' and t.retry_at <= now() and sp.telegram_id > 0
                      %s
                      and sp.telegram_linked_at is not null and u.role in ('FINANCE_MANAGER','ADMIN','SUPER_ADMIN')
                )
                update payout_trial t set retry_at = case when :restricted then 'infinity'::timestamptz
                    else now() + interval '30 seconds' end
                from candidates c where t.public_id = c.public_id and t.status = 'PENDING'
                    and t.notified < c.stage and t.retry_at <= now()
                returning t.*, c.telegram_id, c.stage
                """.formatted(guard.restricted() ? "and sp.telegram_id in (:testChats)" : ""))
                .param("restricted", guard.restricted());
        if (guard.restricted()) query.param("testChats", guard.chats());
        var pending = query.query((rs, i) -> new PayoutAlerts.Alert(0, rs.getLong("tester_id"), rs.getLong("telegram_id"),
                rs.getString("public_id"), rs.getString("network"),
                Transfer.payoutNetKopecks(rs.getLong("amount"), rs.getLong("commission"), rs.getLong("fee")),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("approved_at").toInstant(), rs.getInt("stage"), 1)).list();
        for (var a : pending) {
            var rows = new ArrayList<List<Map<String, Object>>>();
            rows.add(List.of(button("Открыть заявку", "pay:view:" + a.publicId())));
            if (a.stage() < 3) {
                String label = switch (a.stage()) {
                    case 0 -> "Тест · до срока сутки";
                    case 1 -> "Тест · до срока час";
                    default -> "Тест · просрочено";
                };
                rows.add(List.of(button(label, "pay:age:" + a.publicId() + ":" + (a.stage() + 1))));
            }
            rows.add(List.of(button("Все выплаты", "pay:list:0")));
            try {
                guard.requireChat(a.chat());
                telegram.client().sendMessage(a.chat(), "<b>ТЕСТ · деньги не переводить</b>\n" + a.text(), keyboard(rows), null);
                db.update("update payout_trial set notified = ?, retry_at = now() where public_id = ? and notified < ?",
                        a.stage(), a.publicId(), a.stage());
            } catch (RuntimeException error) {
                if (guard.restricted()) {
                    if (!(error instanceof TelegramException e) || e.getCode() <= 0) {
                        log.warn("Пробная выплата: результат отправки неизвестен, требуется ручная проверка.");
                        continue;
                    }
                    db.update("""
                            update payout_trial set retry_at = now() + interval '30 seconds'
                            where public_id = ? and notified < ? and retry_at = 'infinity'
                            """, a.publicId(), a.stage());
                }
                log.warn("Не удалось доставить пробную выплату {}, повтор через 30 секунд", a.publicId());
            }
        }
    }
}
