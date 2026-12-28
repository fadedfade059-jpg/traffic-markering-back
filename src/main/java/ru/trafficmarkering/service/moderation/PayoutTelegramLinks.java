package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.User;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;

/** Проверка владения личным чатом для выплат. Никогда не меняет Telegram для входа в Offer. */
@Service
@RequiredArgsConstructor
public class PayoutTelegramLinks {
    static final String PREFIX = "paylink_";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BCryptPasswordEncoder CODES = new BCryptPasswordEncoder();
    private final JdbcTemplate db;
    private final ModerationTelegram bot;

    public record Invite(String start) {}
    public record Confirmation(String code) {}
    private record Challenge(long chat, String hash) {}

    @Transactional
    public Invite start(User user) {
        if (!bot.enabled() || bot.username() == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Бот модерации сейчас недоступен");
        }
        if (linked(user.getId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала отключите прежний чат выплат");
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        db.update("delete from payout_chat_challenge where expires_at <= now()");
        db.update("""
                insert into payout_chat_challenge (user_id, token_hash, expires_at)
                values (?, ?, now() + interval '10 minutes')
                on conflict (user_id) do update set token_hash = excluded.token_hash,
                    expires_at = excluded.expires_at, telegram_id = null, code_hash = null, attempts = 0
                """, user.getId(), digest(token));
        return new Invite(PREFIX + token);
    }

    /** Только личный /start. После открытия ссылки ещё нужен ввод кода в авторизованном кабинете. */
    @Transactional
    public String open(long chat, String token) {
        if (chat <= 0 || !token.matches("[a-f0-9]{32}")) throw expired();
        var user = db.queryForList("""
                select c.user_id from payout_chat_challenge c join users u on u.id = c.user_id
                 where c.token_hash = ? and c.expires_at > now() and c.telegram_id is null
                   and u.role in ('ADMIN','SUPER_ADMIN','FINANCE_MANAGER') for update of c
                """, Long.class, digest(token)).stream().findFirst().orElseThrow(PayoutTelegramLinks::expired);
        requireFreeChat(chat, user);
        String code = Integer.toString(10_000_000 + RANDOM.nextInt(90_000_000));
        db.update("update payout_chat_challenge set telegram_id = ?, code_hash = ? where user_id = ?",
                chat, CODES.encode(code), user);
        return code;
    }

    /** Неверный код возвращает false, чтобы счётчик попыток сохранился при коммите. */
    @Transactional
    public boolean confirm(User user, String code) {
        long id = user.getId();
        var pending = db.query("""
                select c.telegram_id, c.code_hash from payout_chat_challenge c join users u on u.id = c.user_id
                 where c.user_id = ? and c.expires_at > now() and c.telegram_id is not null and c.attempts < 5
                   and u.role in ('ADMIN','SUPER_ADMIN','FINANCE_MANAGER') for update of c
                """, (rs, i) -> new Challenge(rs.getLong(1), rs.getString(2)), id)
                .stream().findFirst().orElseThrow(PayoutTelegramLinks::expired);
        if (code == null || !code.matches("[0-9]{8}") || !CODES.matches(code, pending.hash())) {
            db.update("update payout_chat_challenge set attempts = attempts + 1 where user_id = ?", id);
            return false;
        }
        requireFreeChat(pending.chat(), id);
        if (linked(id)) throw expired();
        db.update("""
                insert into payout_chat_binding (user_id, telegram_id) values (?, ?)
                on conflict (user_id) do update set telegram_id = excluded.telegram_id, linked_at = now()
                """, id, pending.chat());
        db.update("delete from payout_chat_challenge where user_id = ?", id);
        return true;
    }

    @Transactional
    public void disconnect(User user) {
        long id = user.getId();
        db.update("delete from payout_chat_challenge where user_id = ?", id);
        db.update("""
                insert into payout_chat_binding (user_id) values (?)
                on conflict (user_id) do update set telegram_id = null, linked_at = now()
                """, id);
        db.update("delete from payout_bot_prompt where user_id = ?", id);
        db.update("delete from payout_wallet_ticket where user_id = ?", id);
    }

    private boolean linked(long id) {
        return Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from payout_chat where user_id = ?)", Boolean.class, id));
    }

    private void requireFreeChat(long chat, long id) {
        if (Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from payout_chat_binding where telegram_id = ? and user_id <> ?
                   union all select 1 from studio_profile sp join users u on sp.user_id = u.id
                    where sp.telegram_id = ? and sp.telegram_linked_at is not null and sp.user_id <> ?
                      and u.role in ('ADMIN','SUPER_ADMIN','FINANCE_MANAGER'))
                """, Boolean.class, chat, id, chat, id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Этот Telegram уже связан с другим сотрудником. Выберите другой чат для выплат");
        }
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseStatusException expired() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Ссылка или код недействительны. "
                + "Запросите новую ссылку в разделе «Выплаты» на сайте");
    }
}
