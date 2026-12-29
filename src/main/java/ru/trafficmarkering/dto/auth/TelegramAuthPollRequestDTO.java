package ru.trafficmarkering.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "Получение результата входа и выбор аналитики до подтверждения регистрации на сайте")
public record TelegramAuthPollRequestDTO(
        @NotBlank(message = "Нет секрета входа") @Size(max = 128) String secret,
        @Schema(description = "Переход с согласия пользователя. Пропуск сохраняет выбор этой попытки")
        String trafficEventId,
        @Schema(description = "Явный отказ от привязки имеет приоритет над идентификатором перехода")
        Boolean trafficDeclined
) {
}
