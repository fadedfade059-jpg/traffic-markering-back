-- При переключении старый сервер ещё может подключить партнёра без нового поля.
-- Сохраняем ему прежние условия. Новая версия явно записывает false.
ALTER TABLE partner ALTER COLUMN legacy_customer_rate SET DEFAULT true;
