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
        jdbc.update("DELETE FROM traffic_registration WHERE user_id = ?", userId);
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

    /** Только при первом подтверждении. Учитываем клик до паузы ссылки, даже если на момент регистрации она выключена. */
    public void record(User user, UUID eventId) {
        Instant verifiedAt = user.getVerifiedAt();
        if (eventId == null || verifiedAt == null || !Role.selfRegistrable().contains(user.getRole())) {
            return;
        }
        // Фиксируем способ при создании. Впоследствии пользователь Telegram может добавить почту.
        jdbc.update("""
                INSERT INTO traffic_registration (event_id, user_id, role, registered_at, via_telegram)
                SELECT event_id, ?, ?, ?, ? FROM traffic_visit
                WHERE event_id = ? AND visited_at BETWEEN ? AND ?
                ON CONFLICT DO NOTHING
                """, user.getId(), user.getRole().name(), Timestamp.from(verifiedAt), TelegramIdentity.telegramOnly(user),
                eventId, Timestamp.from(verifiedAt.minus(WINDOW)), Timestamp.from(verifiedAt));
    }
}
