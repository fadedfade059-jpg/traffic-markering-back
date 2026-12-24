package ru.trafficmarkering.service.admin;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.auth.telegram.TelegramIdentity;
import ru.trafficmarkering.service.email.EmailService;
import ru.trafficmarkering.service.wallet.TopUpAddresses;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TopUpAddressService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BCryptPasswordEncoder CODES = new BCryptPasswordEncoder();
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final CurrentUserService current;
    private final TopUpAddresses addresses;
    private final EmailService mail;

    public record Change(long version, String previousAddress, String address,
                         @JsonFormat(shape = JsonFormat.Shape.STRING) Instant changedAt, String changedByName) {}
    public record State(String address, long version,
                        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant updatedAt, List<Change> history) {}
    public record Challenge(UUID challengeId, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant expiresAt) {}
    private record Setting(String address, long version, Instant updatedAt) {}
    private record Notice(String recipient, String previousAddress, Challenge challenge) {}

    public State get() {
        current.require(Role.SUPER_ADMIN);
        return state();
    }

    public Challenge request(String address, long version) {
        // Запрос сохраняется до отправки, но код становится действителен только после приёма письма.
        // Блокировки БД во время сетевого вызова не держим.
        Notice notice = transactions.execute(tx -> {
            User actor = lockActor();
            Setting previous = checkAddress(address, version);
            UUID id = UUID.randomUUID();
            var expires = db.query("""
                    INSERT INTO top_up_address_challenge
                        (actor_id, challenge_id, expected_version, previous_address, address, requested_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, clock_timestamp(), clock_timestamp() + interval '5 minutes')
                    ON CONFLICT (actor_id) DO UPDATE SET
                        challenge_id = excluded.challenge_id, expected_version = excluded.expected_version,
                        previous_address = excluded.previous_address, address = excluded.address,
                        requested_at = excluded.requested_at, expires_at = excluded.expires_at,
                        attempts = 0, code_hash = null
                    WHERE top_up_address_challenge.requested_at <= clock_timestamp() - interval '1 minute'
                    RETURNING expires_at
                    """, (rs, i) -> rs.getTimestamp(1).toInstant(),
                    actor.getId(), id, version, previous.address(), address).stream().findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                            "Повторно запросить код можно через минуту"));
            return new Notice(actor.getUsername(), previous.address(), new Challenge(id, expires));
        });
        String code = Integer.toString(10_000_000 + RANDOM.nextInt(90_000_000));
        String old = notice.previousAddress() == null ? "не настроен" : notice.previousAddress();
        String html = """
                <p>Подтвердите смену адреса для новых пополнений OFFER в сети TRON (TRC-20).</p>
                <p>Старый адрес<br><code>%s</code></p><p>Новый адрес<br><code>%s</code></p>
                <p>Сверьте весь адрес перед подтверждением. Код на 5 минут <b>%s</b></p>
                <p>Если вы не запрашивали смену, никому не сообщайте код и свяжитесь с командой OFFER.</p>
                """.formatted(old, address, code);
        try {
            mail.sendSecurityEmail(notice.recipient(), "OFFER — подтверждение смены адреса пополнения", html);
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Не удалось отправить код. Адрес не изменён. Повторите запрос через минуту");
        }
        if (db.update("""
                UPDATE top_up_address_challenge SET code_hash = ?
                WHERE challenge_id = ? AND expires_at > clock_timestamp()
                """, CODES.encode(code), notice.challenge().challengeId()) != 1) throw expired();
        return notice.challenge();
    }

    public State confirm(UUID challenge, String address, long version, String code) {
        State result = transactions.execute(tx -> {
            User actor = lockActor();
            Setting previous = checkAddress(address, version);
            String hash = db.query("""
                    SELECT code_hash FROM top_up_address_challenge
                    WHERE challenge_id = ? AND actor_id = ? AND expected_version = ? AND address = ?
                      AND previous_address IS NOT DISTINCT FROM ? AND expires_at > clock_timestamp()
                      AND attempts < 5 AND code_hash IS NOT NULL FOR UPDATE
                    """, (rs, i) -> rs.getString(1), challenge, actor.getId(), version, address, previous.address())
                    .stream().findFirst().orElseThrow(TopUpAddressService::expired);
            if (code == null || !code.matches("[0-9]{8}") || !CODES.matches(code, hash)) {
                db.update("""
                        UPDATE top_up_address_challenge SET attempts = attempts + 1,
                            code_hash = CASE WHEN attempts = 4 THEN NULL ELSE code_hash END
                        WHERE challenge_id = ?
                        """, challenge);
                return null; // Ошибку вернём после коммита счётчика попыток.
            }
            if (db.update("""
                    UPDATE top_up_address_challenge SET code_hash = NULL
                    WHERE challenge_id = ? AND expires_at > clock_timestamp()
                    """, challenge) != 1) throw expired();
            int changed = db.update("""
                    WITH changed AS (
                        UPDATE top_up_address SET version = version + 1, address = ?, updated_at = clock_timestamp()
                        WHERE singleton AND version = ? RETURNING version, address, updated_at
                    )
                    INSERT INTO top_up_address_history(version, previous_address, address, actor_id, changed_at)
                    SELECT version, ?, address, ?, updated_at FROM changed
                    """, address, version, previous.address(), actor.getId());
            if (changed != 1) throw stale();
            return state();
        });
        if (result == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неверный код подтверждения");
        return result;
    }

    private User lockActor() {
        User actor = current.require(Role.SUPER_ADMIN);
        if (TelegramIdentity.telegramOnly(actor) || db.queryForList("""
                SELECT id FROM users WHERE id = ? AND role = 'SUPER_ADMIN' AND username = ?
                  AND verified_at IS NOT NULL FOR NO KEY UPDATE
                """, Long.class, actor.getId(), actor.getUsername()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Нужна учётная запись супер-администратора с подтверждённой почтой");
        }
        return actor;
    }

    private Setting checkAddress(String address, long version) {
        if (!PayoutNetwork.TRC20.validAddress(address)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Проверьте адрес TRON (TRC-20)");
        }
        Setting saved = setting();
        if (saved.version() != version) throw stale();
        if (address.equals(saved.address())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Этот адрес уже используется");
        }
        return saved;
    }

    private Setting setting() {
        return db.queryForObject("SELECT address, version, updated_at FROM top_up_address WHERE singleton", (rs, i) -> {
            Timestamp time = rs.getTimestamp("updated_at");
            return new Setting(addresses.resolve(rs.getString("address")), rs.getLong("version"),
                    time == null ? null : time.toInstant());
        });
    }

    private State state() {
        Setting saved = setting();
        var history = db.query("""
                SELECT h.version, h.previous_address, h.address, h.changed_at, u.name
                FROM top_up_address_history h JOIN users u ON u.id = h.actor_id
                WHERE h.version <= ? ORDER BY h.version DESC LIMIT 20
                """, (rs, i) -> new Change(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getTimestamp(4).toInstant(), rs.getString(5)), saved.version());
        return new State(saved.address(), saved.version(), saved.updatedAt(), history);
    }

    private static ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Реквизиты изменились. Обновите страницу");
    }

    private static ResponseStatusException expired() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Запрос недействителен. Запросите новый код");
    }
}
