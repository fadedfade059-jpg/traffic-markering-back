package ru.trafficmarkering.dto.wallet;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Заявка заказчика на пополнение: сколько он собирается перевести")
public class TopUpCreateRequestDTO {

    @NotNull(message = "Сумма обязательна")
    @Positive(message = "Сумма должна быть больше нуля")
    @Schema(description = "Сумма в центах", requiredMode = Schema.RequiredMode.REQUIRED, example = "5000000")
    private Long amountKopecks;

    @PositiveOrZero(message = "Комиссия не может быть отрицательной")
    @Schema(description = "Показанная комиссия с учётом скидки в центах. При расхождении заявка не создаётся")
    private Long expectedCommissionKopecks;

    @Size(max = 34, message = "Проверьте адрес пополнения")
    @Schema(description = "Адрес TRON из кошелька. Если он изменился, обновите данные перед созданием заявки")
    private String expectedTronAddress;
}
