package ru.trafficmarkering.service.application.impl;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.controller.FileController;

/**
 * Запись экрана со статистикой ролика: креатор показывает аналитику площадки (просмотры, география, возраст),
 * менеджер сверяет её с роликом и видит, не накручены ли просмотры.
 */
public final class StatsRecordings {

    static final String REQUIRED = "Приложите запись экрана со статистикой ролика: просмотры, география и возраст зрителей";

    private StatsRecordings() {
    }

    /** Ключ записи — обязателен и только из загрузки записей статистики. */
    public static String requireKey(String value) {
        String key = value == null || value.isBlank() ? null : value.trim();
        if (key == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, REQUIRED);
        }
        if (!key.startsWith(FileController.STATS_RECORDING_PREFIX + "/") || key.contains("..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Файл не из загрузки записи статистики: " + key);
        }
        return key;
    }
}
