package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Личный проход по снимку очереди. Наличие сессии ограничивает выборку только этого менеджера. */
@Service
@RequiredArgsConstructor
public class ModerationSessions {

    public record Progress(boolean active, long remaining, long total, long sessionId) {
        public String label() {
            return active ? "Осталось " + remaining + " из " + total : "";
        }

        public boolean exhausted() {
            return active && remaining == 0;
        }
    }

    private static final Progress NONE = new Progress(false, 0, 0, 0);

    // Если коллега взял ролик из того же снимка, ждём его решения. При его пропуске
    // ролик снова можно выдать. Исправленная версия относится только к следующему проходу.
    private static final String REMAINING = """
            FROM moderation_session_item i
            JOIN application a ON a.id = i.application_id AND a.revision_count = i.revision_count
            WHERE i.moderator_id = s.moderator_id AND NOT i.skipped
              AND a.status = 'PENDING' AND a.revision_requested_at IS NULL
            """;

    private final JdbcTemplate jdbc;

    /** Одна и та же блокировка до выбора отклика, пропуска и смены сессии.
     * Держится до конца общей транзакции с JPA, в том числе при работе нескольких экземпляров. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockModerator(long moderatorId) {
        lock(moderatorId);
    }

    /** Сначала сериализуем действия одного менеджера с началом прохода и его отключением.
     * Назначение перечитывается в очереди после ожидания. Заявку до кампании здесь не блокируем. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockForAction(long assignmentId, long chat) {
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT m.id FROM moderator m JOIN moderation_assignment ma ON ma.moderator_id = m.id
                WHERE ma.id = ? AND ma.status = 'ACTIVE' AND ma.chat_id = ?
                  AND m.enabled AND m.telegram_id = ma.chat_id AND m.chat_id = ma.chat_id
                FOR UPDATE OF m
                """, rs -> { return rs.next(); }, assignmentId, chat));
    }

    private boolean lock(long moderatorId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT enabled FROM moderator WHERE id = ? FOR UPDATE",
                rs -> rs.next() && rs.getBoolean(1), moderatorId));
    }

    @Transactional(readOnly = true)
    public Progress status(long moderatorId) {
        return jdbc.query("SELECT s.id, s.total, (SELECT count(*) " + REMAINING + """
                ) AS remaining FROM moderation_session s WHERE s.moderator_id = ?
                """, rs -> rs.next()
                ? new Progress(true, rs.getLong("remaining"), rs.getLong("total"), rs.getLong("id"))
                : NONE, moderatorId);
    }

    /** Открыть первый проход. Повтор такой команды не заменяет существующий снимок. */
    @Transactional
    public Progress start(long moderatorId) {
        return start(moderatorId, 0);
    }

    /** Следующий проход открывается только с актуальной кнопки и только после исчерпания предыдущего. */
    @Transactional
    public Progress start(long moderatorId, long expectedSessionId) {
        boolean enabled = lock(moderatorId);
        Progress current = status(moderatorId);
        if (!enabled || current.sessionId() != expectedSessionId || current.remaining() > 0) {
            return current;
        }
        if (current.active()) {
            delete(moderatorId);
        }
        jdbc.update("INSERT INTO moderation_session (moderator_id) VALUES (?)", moderatorId);
        // Учитываем ещё свободные работы и собственную активную карточку. Не назначаем
        // ничего заранее, прошлые пропуски не запрещают явный новый проход.
        return jdbc.queryForObject("""
                WITH snapshot AS (
                    INSERT INTO moderation_session_item (moderator_id, application_id, revision_count)
                    SELECT ?, a.id, a.revision_count FROM application a
                    WHERE a.status = 'PENDING' AND a.revision_requested_at IS NULL
                      AND NOT EXISTS (
                          SELECT 1 FROM moderation_assignment m
                          WHERE m.application_id = a.id AND m.status = 'ACTIVE' AND m.moderator_id <> ?
                      )
                    RETURNING 1
                )
                UPDATE moderation_session SET total = (SELECT count(*) FROM snapshot)
                WHERE moderator_id = ? RETURNING id, total
                """, (rs, row) -> new Progress(true, rs.getLong("total"), rs.getLong("total"), rs.getLong("id")),
                moderatorId, moderatorId, moderatorId);
    }

    /** Вызывается после проверки владельца и статуса в транзакции закрытия назначения. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void skip(long moderatorId, UUID applicationId) {
        jdbc.update("""
                UPDATE moderation_session_item SET skipped = TRUE
                WHERE moderator_id = ? AND application_id = ? AND NOT skipped
                """, moderatorId, applicationId);
    }

    /** Только один диспетчер получает сигнал о завершении непустого прохода.
     * Пустой снимок уже показан при старте. Режим не сбрасываем автоматически. */
    @Transactional
    public boolean markFinished(long moderatorId) {
        if (!lock(moderatorId)) {
            return false;
        }
        int changed = jdbc.update("""
                UPDATE moderation_session s SET finished_at = now()
                WHERE s.moderator_id = ? AND s.finished_at IS NULL AND s.total > 0
                  AND NOT EXISTS (SELECT 1
                """ + REMAINING + ")", moderatorId);
        if (changed == 0) {
            return false;
        }
        jdbc.update("DELETE FROM moderation_session_item WHERE moderator_id = ?", moderatorId);
        return true;
    }

    @Transactional
    public Progress finish(long moderatorId, long expectedSessionId) {
        lock(moderatorId);
        Progress current = status(moderatorId);
        if (current.active() && current.sessionId() == expectedSessionId) {
            delete(moderatorId);
            return NONE;
        }
        return current;
    }

    /** При отключении менеджера закрываем любую сессию, включая уже исчерпанную. */
    @Transactional
    public Progress finish(long moderatorId) {
        lock(moderatorId);
        delete(moderatorId);
        return NONE;
    }

    private void delete(long moderatorId) {
        jdbc.update("DELETE FROM moderation_session WHERE moderator_id = ?", moderatorId);
    }
}
