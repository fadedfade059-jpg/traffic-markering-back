package ru.trafficmarkering.repository.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.dto.admin.TrafficLinkDTO;
import ru.trafficmarkering.repository.GetterTrafficLinks;
import ru.trafficmarkering.repository.SaverTrafficLinks;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class TrafficLinkManager implements GetterTrafficLinks, SaverTrafficLinks {

    private final JdbcTemplate jdbc;

    @Override
    public List<TrafficLinkDTO> list(Instant since) {
        return jdbc.query("""
                SELECT l.code, l.name, l.enabled, l.created_at,
                       count(v.visited_at) AS total_visits,
                       count(*) FILTER (WHERE v.visited_at >= coalesce(?::timestamptz, '-infinity')) AS period_visits
                FROM traffic_link l LEFT JOIN traffic_visit v ON v.code = l.code
                GROUP BY l.code
                ORDER BY l.created_at DESC, l.code
                """, (rs, row) -> new TrafficLinkDTO(
                rs.getString("code"), rs.getString("name"), rs.getBoolean("enabled"),
                rs.getTimestamp("created_at").toInstant(), rs.getLong("total_visits"), rs.getLong("period_visits")),
                since == null ? null : Timestamp.from(since));
    }

    @Override
    public Optional<Instant> create(String code, String name, String nameKey) {
        return jdbc.query("""
                INSERT INTO traffic_link (code, name, name_key) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING RETURNING created_at
                """, (rs, row) -> rs.getTimestamp(1).toInstant(), code, name, nameKey).stream().findFirst();
    }

    @Override
    public boolean setEnabled(String code, boolean enabled) {
        return jdbc.update("UPDATE traffic_link SET enabled = ? WHERE code = ?", enabled, code) == 1;
    }

    @Override
    public void recordVisit(String code, UUID eventId) {
        // Проверка статуса и дедупликация повторной отправки события — в одном запросе.
        jdbc.update("""
                INSERT INTO traffic_visit (event_id, code)
                SELECT ?, code FROM traffic_link WHERE code = ? AND enabled
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, code);
    }

    @Override
    public long countVisits(Instant fromInclusive, Instant toExclusive) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM traffic_visit WHERE visited_at >= ? AND visited_at < ?
                """, Long.class, Timestamp.from(fromInclusive), Timestamp.from(toExclusive));
    }
}
