-- Запись экрана со статистикой ролика (просмотры, гео, возраст), которую креатор прикладывает при подаче
ALTER TABLE application
    ADD COLUMN stats_recording_key VARCHAR(512);

-- Запись уходит менеджеру отдельным сообщением перед карточкой: его тоже убираем, когда заявка снята
ALTER TABLE moderation_assignment
    ADD COLUMN stats_message_id BIGINT,
    ADD COLUMN stats_file_id    VARCHAR(256);
