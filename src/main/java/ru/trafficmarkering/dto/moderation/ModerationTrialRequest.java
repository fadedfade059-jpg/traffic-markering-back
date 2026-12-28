package ru.trafficmarkering.dto.moderation;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.UUID;

@Schema(description = "Проверка отправки и приёмки видео без создания оплачиваемого отклика")
public record ModerationTrialRequest(
        @NotBlank(message = "Выберите менеджера") @Size(max = 64) String moderatorUsername,
        @NotBlank(message = "Вставьте ссылку на ролик") @Size(max = 1024) String videoUrl,
        @Schema(description = "Без оффера используем тестовую ставку 1 $ за 1 000 просмотров")
        UUID campaignId,
        @Size(max = 64) String contentTopic,
        @Schema(description = "Не задано — попытаться получить просмотры с площадки")
        @Min(value = 0, message = "Число просмотров не может быть отрицательным")
        @Max(value = 10_000_000_000L, message = "Не больше 10 млрд просмотров") Long views,
        @Size(max = 1024) String statsRecordingKey
) {
}
