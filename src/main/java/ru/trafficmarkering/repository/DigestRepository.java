package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.dto.admin.DigestStatusDTO;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Все переходы состояния атомарны. Во время сетевого вызова Telegram транзакции нет. */
@Repository
@RequiredArgsConstructor
public class DigestRepository {

    private static final String ADMIN = """
            exists (select 1 from users u where u.id = d.user_id and u.role in ('ADMIN', 'SUPER_ADMIN'))
            """;
    private static final String DUE = """
            d.confirmed_at <= :cutoff and (d.report_day is null or d.report_day < :day
                or (d.report_day = :day and d.attempts < 3 and d.retry_at <= :now))
            and
            """ + ADMIN;

    private final JdbcClient jdbc;

    public DigestStatusDTO status(long owner, String botUsername) {
        return jdbc.sql("""
                select id, recipient, expires_at from moderation_digest
                where user_id = ? and (confirmed_at is not null or expires_at > now())
                """).param(owner).query((rs, i) -> {
            String label = rs.getString("recipient");
            Timestamp until = rs.getTimestamp("expires_at");
            if (until == null) {
                return new DigestStatusDTO(botUsername, label, null, null, null);
            }
            UUID pendingId = label == null ? null : rs.getObject("id", UUID.class);
            return new DigestStatusDTO(botUsername, null, label, pendingId, until.toInstant());
        }).optional().orElseGet(() -> new DigestStatusDTO(botUsername, null, null, null, null));
    }

    public boolean invite(long owner, byte[] hash, Instant expiresAt) {
        return jdbc.sql("""
                insert into moderation_digest (user_id, id, invite_hash, expires_at)
                values (?, ?, ?, ?)
                on conflict (user_id) do update set
                    id = excluded.id, invite_hash = excluded.invite_hash, expires_at = excluded.expires_at,
                    telegram_id = null, recipient = null
                where moderation_digest.confirmed_at is null
                """).params(owner, UUID.randomUUID(), hash, Timestamp.from(expiresAt)).update() == 1;
    }

    public boolean open(byte[] hash, long chat, String label) {
        return jdbc.sql("""
                update moderation_digest d set invite_hash = null, telegram_id = ?, recipient = ?
                where invite_hash = ? and expires_at > now() and
                """ + ADMIN).params(chat, label, hash).update() == 1;
    }

    public boolean confirm(long owner, UUID id) {
        return jdbc.sql("""
                update moderation_digest d set confirmed_at = now(), expires_at = null
                where user_id = ? and id = ? and telegram_id is not null and expires_at > now() and
                """ + ADMIN).params(owner, id).update() == 1;
    }

    public void disable(long owner) {
        jdbc.sql("delete from moderation_digest where user_id = ?").param(owner).update();
    }

    public void optOut(long chat) {
        jdbc.sql("delete from moderation_digest where telegram_id = ?").param(chat).update();
    }

    public boolean subscribed(long chat) {
        return jdbc.sql("""
                select count(*) from moderation_digest d
                where telegram_id = ? and confirmed_at is not null and
                """ + ADMIN).param(chat).query(Long.class).single() == 1;
    }

    public void cleanup() {
        jdbc.sql("delete from moderation_digest d where expires_at <= now() or not " + ADMIN).update();
    }

    public List<UUID> due(LocalDate day, Instant cutoff, Instant now) {
        return jdbc.sql("select id from moderation_digest d where " + DUE)
                .param("day", day).param("cutoff", Timestamp.from(cutoff)).param("now", Timestamp.from(now))
                .query(UUID.class).list();
    }

    /** Перепроверяем права, подписку и дату после расчёта. Через 5 минут незавершённую отправку можно повторить. */
    public Optional<Long> claim(UUID id, LocalDate day, Instant cutoff, Instant now) {
        return jdbc.sql("""
                update moderation_digest d set attempts = case when report_day = :day then attempts + 1 else 1 end,
                    report_day = :day, retry_at = :retry
                where id = :id and
                """ + DUE + " returning telegram_id")
                .param("id", id).param("day", day).param("cutoff", Timestamp.from(cutoff))
                .param("now", Timestamp.from(now)).param("retry", Timestamp.from(now.plus(5, ChronoUnit.MINUTES)))
                .query(Long.class).optional();
    }

    public void sent(UUID id, LocalDate day) {
        jdbc.sql("update moderation_digest set retry_at = null where id = ? and report_day = ?")
                .params(id, day).update();
    }
}
