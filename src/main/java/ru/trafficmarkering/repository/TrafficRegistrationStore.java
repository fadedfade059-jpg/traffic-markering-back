package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class TrafficRegistrationStore {

    private static final Duration WINDOW = Duration.ofDays(30);

    private final JdbcTemplate jdbc;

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
        jdbc.update("""
                INSERT INTO traffic_registration (event_id, user_id, role, registered_at)
                SELECT event_id, ?, ?, ? FROM traffic_visit
                WHERE event_id = ? AND visited_at BETWEEN ? AND ?
                ON CONFLICT DO NOTHING
                """, user.getId(), user.getRole().name(), Timestamp.from(verifiedAt), eventId,
                Timestamp.from(verifiedAt.minus(WINDOW)), Timestamp.from(verifiedAt));
    }
}
