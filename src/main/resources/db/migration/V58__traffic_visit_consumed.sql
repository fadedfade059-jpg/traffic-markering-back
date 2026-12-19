-- Повтор одного события не должен дать новую регистрацию даже после удаления
-- связи с аккаунтом. Признак использования не хранит данные пользователя.
ALTER TABLE traffic_visit ADD COLUMN registration_consumed BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE traffic_visit v SET registration_consumed = TRUE
FROM traffic_registration r WHERE r.event_id = v.event_id;

-- При отзыве удаляем метку и из незавершённых попыток с тем же событием.
CREATE INDEX idx_users_pending_traffic ON users (pending_traffic_event_id)
    WHERE pending_traffic_event_id IS NOT NULL;
CREATE INDEX idx_telegram_auth_traffic ON telegram_auth (traffic_event_id)
    WHERE traffic_event_id IS NOT NULL;
