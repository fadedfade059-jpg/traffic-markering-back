package ru.trafficmarkering.brand.bot;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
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

    // Отмечаем брони до обращения к Telegram, чтобы при рестарте или втором экземпляре не отправить их дважды.
    @Scheduled(fixedDelayString="PT5M",initialDelayString="PT1M")
    void remind() {
        if (!client.enabled()) return;
        var due = db.queryForList("""
                with claimed as (
                    update brand_task t set reminded_at=now() from studio_profile sp
                    where sp.user_id=t.creator_id and sp.telegram_id is not null
                      and t.status='RESERVED' and t.reminded_at is null and t.expires_at>now()
                      and t.created_at<=now()-interval '12 hours'
                      and not exists(select from brand_post p where p.task_id=t.id)
                    returning t.creator_id,t.id,t.campaign_id,t.expires_at,sp.telegram_id
                )
                select * from claimed order by expires_at
                """);
        var groups = new LinkedHashMap<Long,List<Map<String,Object>>>();
        for (var row : due)
            groups.computeIfAbsent((Long)row.get("telegram_id"),k -> new ArrayList<>()).add(row);
        groups.forEach(this::send);
    }

    private void send(Long chat,List<Map<String,Object>> tasks) {
        try {
            if (profiles.findByTelegramId(chat).filter(p -> p.getUserId().equals(tasks.getFirst().get("creator_id"))).isEmpty()) return;
            List<List<Map<String,Object>>> rows = new ArrayList<>();
            for (var task : tasks) {
                Instant until = ((java.sql.Timestamp)task.get("expires_at")).toInstant();
                if (until.isAfter(Instant.now()))
                    rows.add(List.of(btn("Задание " + (rows.size()+1) + " · до " + DATE.format(until) + " МСК",
                            "job",task.get("campaign_id"),task.get("id"))));
            }
            if (!rows.isEmpty()) client.sendMessage(chat,"<b>Бренд-аккаунты</b>\n\nЕсть брони без подтверждённых публикаций. "
                    + "Откройте задание и пришлите ссылку в течение 24 часов с момента выдачи.",keyboard(rows),null);
        } catch (RuntimeException e) {
            log.warn("Напоминание о бронях не доставлено ({})",e.getClass().getSimpleName());
        }
    }
}
