package ru.trafficmarkering.dto.earnings;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import ru.trafficmarkering.model.wallet.PayoutNetwork;

import java.io.IOException;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Заявка креатора на вывод USDT")
public class PayoutCreateRequestDTO {

    @NotNull(message = "Сумма обязательна")
    @Positive(message = "Сумма должна быть больше нуля")
    @Schema(description = "Сколько вывести, в центах; не больше доступного",
            requiredMode = Schema.RequiredMode.REQUIRED, example = "300000")
    @JsonDeserialize(using = CentsDeserializer.class)
    private Long amountKopecks;

    @NotNull(message = "Обновите страницу и выберите сеть вывода")
    private PayoutNetwork network;

    @NotBlank(message = "Укажите адрес кошелька")
    @Size(max = 64)
    @Schema(description = "Адрес в выбранной сети USDT", example = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE")
    private String walletAddress;

    @NotNull(message = "Обновите страницу и подтвердите сумму после комиссий")
    @Positive(message = "Сумма после комиссий должна быть больше нуля")
    @Schema(description = "Сумма к получению после обеих комиссий в центах, показанная креатору", example = "269450")
    @JsonDeserialize(using = CentsDeserializer.class)
    private Long expectedTransferKopecks;

    @Null(message = "Старая форма вывода. Обновите страницу и проверьте комиссии")
    @Schema(hidden = true)
    private String tronAddress;

    /** Jackson по умолчанию отбрасывает дробную часть при чтении Long. Обе суммы должны быть точными. */
    static class CentsDeserializer extends JsonDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Long.class, "Укажите целое число центов");
            }
            return parser.getLongValue();
        }
    }
}
