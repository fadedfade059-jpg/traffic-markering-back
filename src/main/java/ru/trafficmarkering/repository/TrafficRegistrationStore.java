package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.service.auth.telegram.TelegramIdentity;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class TrafficRegistrationStore {

    private static final Duration WINDOW = Duration.ofDays(30);

    private final JdbcTemplate jdbc;

    /** Храним один признак возврата, без истории сессий или просмотренных страниц. */
    public void noteReturn(long userId) {
        jdbc.update("""
                UPDATE traffic_registration r SET returned_after_day = TRUE
                FROM traffic_visit v WHERE r.event_id = v.event_id AND r.user_id = ?
                  AND NOT r.returned_after_day AND r.registered_at <= now() - interval '24 hours'
                  AND v.visited_at > now() - interval '12 months'
                """, userId);
    }

    public boolean attributed(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM traffic_registration JOIN traffic_visit USING (event_id)
                               WHERE user_id = ? AND visited_at > now() - interval '12 months')
                """, Boolean.class, userId));
    }

    public void revoke(long userId) {
        // Сайт мог одновременно подготовить вход через Telegram и отправить код на почту.
        // Отзываем связь и у этих незавершённых попыток, не затрагивая сами коды входа.
        jdbc.update("""
                WITH revoked AS (
                    DELETE FROM traffic_registration WHERE user_id = ? RETURNING event_id
                ), cleared_telegram AS (
                    UPDATE telegram_auth a SET traffic_event_id = NULL
                    FROM revoked r WHERE a.traffic_event_id = r.event_id
                )
                UPDATE users u SET pending_traffic_event_id = NULL
                FROM revoked r WHERE u.pending_traffic_event_id = r.event_id
                """, userId);
    }

    public void expire() {
        // После удаления связи счётчик анонимных переходов сохраняется.
        jdbc.update("""
                DELETE FROM traffic_registration r USING traffic_visit v
                WHERE r.event_id = v.event_id AND v.visited_at <= now() - interval '12 months'
                """);
        jdbc.update("""
                UPDATE users u SET pending_traffic_event_id = NULL
                WHERE u.pending_traffic_event_id IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM traffic_visit v WHERE v.event_id = u.pending_traffic_event_id
                      AND v.visited_at >= now() - interval '30 days')
                """);
    }

    /** Метка необязательна, ошибка аналитики в запросе не должна прерывать авторизацию. */
    public static UUID parseEvent(String value) {
        if (value == null || value.length() != 36) {
            return null;
        }
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equalsIgnoreCase(value) ? id : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** Предварительная проверка при смене метки. При подтверждении проверяем ещё раз под блокировкой. */
    public boolean isEligible(UUID eventId, Instant at) {
        return eventId != null && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM traffic_visit
                               WHERE event_id = ? AND NOT registration_consumed AND visited_at BETWEEN ? AND ?)
                """, Boolean.class, eventId, Timestamp.from(at.minus(WINDOW)), Timestamp.from(at)));
    }

    public void record(User user, UUID eventId) {
        record(user, eventId, null);
    }

    /** При первом подтверждении предпочитаем новый допустимый клик. Пауза ссылки не отменяет прошлые переходы. */
    public void record(User user, UUID preferred, UUID fallback) {
        Instant verifiedAt = user.getVerifiedAt();
        if ((preferred == null && fallback == null) || verifiedAt == null || !Role.selfRegistrable().contains(user.getRole())) {
            return;
        }
        // Выбор, блокировка и запись одного перехода выполняются в одном запросе.
        // Способ входа фиксируется при создании: пользователь Telegram может добавить почту позже.
        jdbc.update("""
                WITH eligible AS (
                    SELECT event_id FROM traffic_visit
                    WHERE event_id IN (?, ?) AND NOT registration_consumed AND visited_at BETWEEN ? AND ?
                    ORDER BY (event_id = ?) DESC
                    LIMIT 1
                    FOR UPDATE
                ), recorded AS (
                    INSERT INTO traffic_registration (event_id, user_id, role, registered_at, via_telegram)
                    SELECT event_id, ?, ?, ?, ? FROM eligible
                    ON CONFLICT DO NOTHING RETURNING event_id
                )
                UPDATE traffic_visit v SET registration_consumed = TRUE
                FROM recorded r WHERE r.event_id = v.event_id
                """, preferred, fallback, Timestamp.from(verifiedAt.minus(WINDOW)), Timestamp.from(verifiedAt), preferred,
                user.getId(), user.getRole().name(), Timestamp.from(verifiedAt), TelegramIdentity.telegramOnly(user));
    }
}
