package ru.trafficmarkering.dto.campaign;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "Медианы по запущенным объявлениям площадки; пока объявлений нет — базовые значения")
public record CampaignBenchmarkDTO(
        @Schema(description = "Медианная ставка за 1000 просмотров, в центах", example = "15000")
        long medianRatePerThousandKopecks,
        @Schema(description = "Медианный бюджет объявления, в центах", example = "10000000")
        long medianBudgetKopecks,
        @Schema(description = "Минимальный бюджет, с которым объявление можно запустить, в центах", example = "1000000")
        long minBudgetKopecks,
        @Schema(description = "Самые популярные тематики, до 10, со средними ставками за 1000 просмотров, "
                + "в порядке показа; остальные — поиском в /api/campaigns/topics")
        List<CampaignTopicDTO> topics
) {
}
