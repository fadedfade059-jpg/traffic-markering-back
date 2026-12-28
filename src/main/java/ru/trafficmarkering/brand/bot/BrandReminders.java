package ru.trafficmarkering.brand.bot;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.time.Instant;
import java.util.*;

import static ru.trafficmarkering.brand.bot.BrandChat.*;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

@Component
@Slf4j
@RequiredArgsConstructor
class BrandReminders {
    private final JdbcTemplate db;
    private final TelegramClient client;
    private final StudioProfileRepository profiles;
    @Autowired private DeliveryGuard guard = DeliveryGuard.standard();

    // Отмечаем брони до обращения к Telegram, чтобы при рестарте или втором экземпляре не отправить их дважды.
    @Scheduled(fixedDelayString="PT5M",initialDelayString="PT1M")
    void remind() {
        if (!client.enabled() || (guard.restricted() && guard.chats().isEmpty())) return;
        var due = db.queryForList("""
                with claimed as (
                    update brand_task t set reminded_at=clock_timestamp(),reminder_attempts=t.reminder_attempts+1
                    from studio_profile sp join users u on u.id=sp.user_id
                    where sp.user_id=t.creator_id and sp.telegram_id>0 and u.role in ('CREATOR','ADMIN','SUPER_ADMIN')
                      and (? or sp.telegram_id=any(?))
                      and t.reminder_attempts<3 and (t.reminder_next_at is null or t.reminder_next_at<=now())
                      and t.status='RESERVED' and t.reminded_at is null and t.expires_at>now()
                      and t.created_at<=now()-interval '12 hours'
                      and not exists(select from brand_post p where p.task_id=t.id)
                    returning t.creator_id,t.id,t.campaign_id,t.expires_at,sp.telegram_id,t.reminded_at
                )
                select * from claimed order by expires_at
                """,!guard.restricted(),new SqlArrayValue("bigint",guard.chats().toArray()));
        var groups = new LinkedHashMap<Long,List<Map<String,Object>>>();
        for (var row : due)
            groups.computeIfAbsent((Long)row.get("telegram_id"),k -> new ArrayList<>()).add(row);
        groups.forEach(this::send);
    }

    // One fresh snapshot per chat. A web action can still commit after this read.
    private List<Map<String,Object>> current(Long chat,Long creator,List<Map<String,Object>> tasks) {
        var args = new ArrayList<Object>();
        args.add(chat);
        args.add(creator);
        for (var task : tasks) {
            args.add(task.get("id"));
            args.add(task.get("reminded_at"));
            args.add(task.get("creator_id"));
        }
        String claims = String.join(",",Collections.nCopies(tasks.size(),"(?::uuid,?::timestamptz,?::bigint)"));
        return db.queryForList("""
                select t.id,t.campaign_id,t.expires_at,t.reminded_at
                from brand_task t join studio_profile sp on sp.user_id=t.creator_id join users u on u.id=t.creator_id
                where sp.telegram_id=? and sp.telegram_id>0 and t.creator_id=? and u.role in ('CREATOR','ADMIN','SUPER_ADMIN')
                  and t.status='RESERVED' and t.created_at<=now()-interval '12 hours' and t.expires_at>now()
                  and not exists(select from brand_post p where p.task_id=t.id)
                  and (t.id,t.reminded_at,t.creator_id) in (%s)
                order by t.expires_at,t.id
                """.formatted(claims),args.toArray());
    }

    private void send(Long chat,List<Map<String,Object>> tasks) {
        if (!guard.allowsChat(chat)) return;
        List<Map<String,Object>> fresh = List.of();
        try {
            var linked = profiles.findByTelegramId(chat);
            if (linked.isEmpty()) return;
            List<List<Map<String,Object>>> rows = new ArrayList<>();
            fresh = current(chat,linked.get().getUserId(),tasks);
            for (var task : fresh) {
                Instant until = ((java.sql.Timestamp)task.get("expires_at")).toInstant();
                if (until.isAfter(Instant.now()))
                    rows.add(List.of(btn("Задание " + (rows.size()+1) + " · до " + DATE.format(until) + " МСК",
                            "job",task.get("campaign_id"),task.get("id"))));
            }
            if (!rows.isEmpty()) client.sendMessage(chat,"<b>Бренд-аккаунты</b>\n\nЕсть брони без подтверждённых публикаций. "
                    + "Откройте задание и пришлите ссылку в течение 24 часов с момента выдачи.",keyboard(rows),null);
        } catch (TelegramClient.TelegramException e) {
            // Only explicit temporary refusals are safe to retry. Unknown ACK stays claimed.
            if (e.getCode()==429 || e.getCode()==503) {
                int retryAfter = Objects.requireNonNullElse(e.getRetryAfterSeconds(),0);
                for (var task:fresh) db.update("""
                        update brand_task set reminded_at=null,
                          reminder_next_at=clock_timestamp()+greatest(reminder_attempts*300,?)*interval '1 second'
                        where id=? and reminded_at=? and reminder_attempts<3 and expires_at>now() and status='RESERVED'
                          and not exists(select from brand_post p where p.task_id=brand_task.id)
                        """,retryAfter,task.get("id"),task.get("reminded_at"));
            }
            log.warn("Telegram не подтвердил напоминание о бронях (код {})",e.getCode());
        } catch (RuntimeException e) {
            log.warn("Напоминание о бронях не доставлено ({})",e.getClass().getSimpleName());
        }
    }
}
