package ru.trafficmarkering.dto.application;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record ApplicationRevisionRequestDTO(
        @NotBlank(message = "Приложите новую запись статистики")
        @Size(max = 512, message = "Некорректный ключ записи") String statsRecordingKey,
        @NotNull(message = "Укажите номер доработки")
        @Positive(message = "Некорректный номер доработки") Integer revisionCount
) {}
