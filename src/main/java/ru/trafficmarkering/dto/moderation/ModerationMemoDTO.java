package ru.trafficmarkering.dto.moderation;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

@Schema(description = "Внутренняя памятка по проверке роликов объявления")
public record ModerationMemoDTO(
        @JsonProperty(required = true)
        @Size(max = 500, message = "Памятка не длиннее 500 символов")
        @Schema(description = "Краткие правила для менеджера. Пустая строка или null очищает памятку")
        String memo
) {
}
