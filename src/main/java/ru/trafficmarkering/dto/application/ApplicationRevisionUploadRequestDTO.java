package ru.trafficmarkering.dto.application;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record ApplicationRevisionUploadRequestDTO(
        @NotBlank(message = "Укажите имя файла")
        @Size(max = 255, message = "Имя файла не длиннее 255 символов") String filename,
        @NotBlank(message = "Укажите тип записи") String contentType,
        @NotNull(message = "Укажите номер доработки")
        @Positive(message = "Некорректный номер доработки") Integer revisionCount
) {}
