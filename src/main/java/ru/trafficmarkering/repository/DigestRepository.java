package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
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
import java.util.Set;

/** Все переходы состояния атомарны. Во время сетевого вызова Telegram транзакции нет. */
@Repository
@RequiredArgsConstructor
public class DigestRepository {

    // Время привязки исключает восстановление старой автоподписки после отвязки и повторного входа.
    private static final String VALID_LINK = """
            (d.linked_at is null or exists (
                select 1 from studio_profile sp where sp.user_id = d.user_id
                    and sp.telegram_id = d.telegram_id and sp.telegram_linked_at = d.linked_at))
            """;
    private static final String ELIGIBLE = """
            (exists (select 1 from users u where u.id = d.user_id and u.role in ('ADMIN', 'SUPER_ADMIN'))
             and
            """ + VALID_LINK + ")";
    private static final String LINKED_ADMIN = """
            from studio_profile sp join users u on u.id = sp.user_id
            where sp.telegram_id = :chat and sp.telegram_linked_at is not null
              and u.role in ('ADMIN', 'SUPER_ADMIN')
            """;
    private static final String DUE = """
            d.confirmed_at <= :cutoff and (d.report_day is null or d.report_day < :day
                or (d.report_day = :day and d.attempts < 3 and d.retry_at <= :now))
            and
            """ + ELIGIBLE;

    private final JdbcClient jdbc;

    public DigestStatusDTO status(long owner, String botUsername) {
        return jdbc.sql("""
                select id, recipient, expires_at from moderation_digest d
                where user_id = ? and (confirmed_at is not null or expires_at > now()) and
                """ + ELIGIBLE).param(owner).query((rs, i) -> {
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
                insert into moderation_digest as d (user_id, id, invite_hash, expires_at)
                select id, ?, ?, ? from users where id = ? and role in ('ADMIN', 'SUPER_ADMIN')
                on conflict (user_id) do update set
                    id = excluded.id, invite_hash = excluded.invite_hash, expires_at = excluded.expires_at,
                    telegram_id = null, recipient = null, linked_at = null, confirmed_at = null,
                    report_day = null, attempts = 0, retry_at = null
                where d.confirmed_at is null or not
                """ + VALID_LINK).params(UUID.randomUUID(), hash, Timestamp.from(expiresAt), owner).update() == 1;
    }

    /** Погашение ссылки и подтверждение — один UPDATE. Чужой чат требует ручной сверки на сайте. */
    public boolean open(byte[] hash, long chat, String label) {
        if (chat <= 0) {
            return false;
        }
        try {
            return jdbc.sql("""
                    update moderation_digest d set invite_hash = null, telegram_id = :chat, recipient = :label,
                        linked_at = sp.telegram_linked_at,
                        confirmed_at = case when sp.telegram_linked_at is not null then now() end,
                        expires_at = case when sp.telegram_linked_at is null then d.expires_at end
                    from users u left join studio_profile sp on sp.user_id = u.id and sp.telegram_id = :chat
                    where u.id = d.user_id and u.role in ('ADMIN', 'SUPER_ADMIN')
                        and d.invite_hash = :hash and d.expires_at > now()
                        -- Проверяем саму подписку, а не только возможность автоподтверждения.
                        -- Занятый чат не должен стать вторым ожидающим получателем.
                        and not exists (select 1 from moderation_digest existing
                                        where existing.telegram_id = :chat and existing.confirmed_at is not null)
                    """).param("chat", chat).param("label", label).param("hash", hash).update() == 1;
        } catch (DuplicateKeyException conflict) {
            // Другой администратор одновременно подтвердил этот чат. Не изменяем его подписку.
            return false;
        }
    }

    public boolean linkedAdmin(long chat) {
        return chat > 0 && jdbc.sql("select exists (select 1 " + LINKED_ADMIN + ")")
                .param("chat", chat).query(Boolean.class).single();
    }

    /** Подписка из личного чата бота. Кнопка может быть старой, поэтому повторно проверяем связь и роль. */
    public boolean connectLinked(long chat, String label) {
        if (chat <= 0) {
            return false;
        }
        try {
            return jdbc.sql("""
                    insert into moderation_digest as d (user_id, id, telegram_id, recipient, confirmed_at, linked_at)
                    select sp.user_id, :id, sp.telegram_id, :label, now(), sp.telegram_linked_at
                    """ + LINKED_ADMIN + """
                      and not exists (select 1 from moderation_digest existing
                                      where existing.telegram_id = :chat and existing.confirmed_at is not null
                                        and existing.user_id <> sp.user_id)
                    on conflict (user_id) do update set
                        id = excluded.id, invite_hash = null, expires_at = null,
                        telegram_id = excluded.telegram_id, recipient = excluded.recipient,
                        confirmed_at = excluded.confirmed_at, linked_at = excluded.linked_at,
                        report_day = null, attempts = 0, retry_at = null
                    where d.confirmed_at is null or not
                    """ + VALID_LINK).param("chat", chat).param("id", UUID.randomUUID())
                    .param("label", label).update() == 1;
        } catch (DuplicateKeyException conflict) {
            return false;
        }
    }

    public Optional<Long> recipient(long owner) {
        return jdbc.sql("""
                select telegram_id from moderation_digest d
                where user_id = ? and confirmed_at is not null and
                """ + ELIGIBLE).param(owner).query(Long.class).optional();
    }

    public boolean confirm(long owner, UUID id) {
        return jdbc.sql("""
                update moderation_digest d set confirmed_at = now(), expires_at = null
                where user_id = ? and id = ? and telegram_id is not null and expires_at > now() and
                """ + ELIGIBLE).params(owner, id).update() == 1;
    }

    public void disable(long owner) {
        jdbc.sql("delete from moderation_digest where user_id = ?").param(owner).update();
    }

    public void optOut(long chat) {
        jdbc.sql("delete from moderation_digest where telegram_id = ?").param(chat).update();
    }

    /** Проверяем фактического владельца подтверждённой подписки, не роль из старой сессии. */
    public boolean maySeeFinance(long chat) {
        return jdbc.sql("""
                select exists (select 1 from moderation_digest d join users u on u.id = d.user_id
                    where d.telegram_id = ? and d.confirmed_at is not null and d.linked_at is not null
                      and u.role = 'SUPER_ADMIN' and
                """ + VALID_LINK + ")").param(chat).query(Boolean.class).single();
    }

    public boolean subscribed(long chat) {
        return jdbc.sql("""
                select count(*) from moderation_digest d
                where telegram_id = ? and confirmed_at is not null and
                """ + ELIGIBLE).param(chat).query(Long.class).single() == 1;
    }

    public void cleanup() {
        jdbc.sql("delete from moderation_digest d where expires_at <= now() or not " + ELIGIBLE).update();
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

    // In test mode recheck the allowlist in the same statement that claims the recipient.
    public List<UUID> dueForChats(LocalDate day, Instant cutoff, Instant now, Set<Long> chats) {
        if (chats.isEmpty()) return List.of();
        return jdbc.sql("select id from moderation_digest d where d.telegram_id in (:chats) and " + DUE)
                .param("chats", chats).param("day", day).param("cutoff", Timestamp.from(cutoff))
                .param("now", Timestamp.from(now)).query(UUID.class).list();
    }

    public Optional<Long> claimForChats(UUID id, LocalDate day, Instant cutoff, Instant now, Set<Long> chats) {
        if (chats.isEmpty()) return Optional.empty();
        return jdbc.sql("""
                update moderation_digest d set attempts = case when report_day = :day then attempts + 1 else 1 end,
                    report_day = :day, retry_at = 'infinity'
                where id = :id and telegram_id in (:chats) and
                """ + DUE + " returning telegram_id")
                .param("id", id).param("chats", chats).param("day", day).param("cutoff", Timestamp.from(cutoff))
                .param("now", Timestamp.from(now)).query(Long.class).optional();
    }

    public void retryRefused(UUID id, LocalDate day, Instant now) {
        jdbc.sql("update moderation_digest set retry_at = ? where id = ? and report_day = ? and retry_at = 'infinity'")
                .params(Timestamp.from(now.plus(5, ChronoUnit.MINUTES)), id, day).update();
    }

    public void sent(UUID id, LocalDate day) {
        jdbc.sql("update moderation_digest set retry_at = null where id = ? and report_day = ?")
                .params(id, day).update();
    }
}
