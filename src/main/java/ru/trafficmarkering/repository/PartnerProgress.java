package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.model.Role;

import java.time.Instant;
import java.util.Map;
import java.util.HashMap;

@Repository
@RequiredArgsConstructor
public class PartnerProgress {
    private final JdbcTemplate db;

    public void lockAccount(long userId) {
        db.queryForObject("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", Long.class, userId);
    }

    public void lockPartner(long partnerId) {
        db.queryForObject("SELECT id FROM partner WHERE id = ? FOR NO KEY UPDATE", Long.class, partnerId);
    }

    /** Исключаем текущий взнос даже при досрочном flush. Остальные взносы того же
     * заказчика сохраняют ему уже полученный статус активного участника. */
    public int activeBefore(long partnerId, Role role, long transactionId) {
        return db.queryForObject("""
                SELECT count(DISTINCT referral_id) FROM referral_qualifier
                WHERE partner_id = ? AND role = ? AND top_up_id IS DISTINCT FROM ?
                """, Integer.class, partnerId, role.name(), transactionId);
    }

    public Map<Long, Instant> activations(long partnerId) {
        Map<Long, Instant> result = new HashMap<>();
        db.query("SELECT referral_id, activated_at FROM referral_activation WHERE partner_id = ?",
                rs -> { result.put(rs.getLong(1), rs.getTimestamp(2).toInstant()); }, partnerId);
        return result;
    }
}
