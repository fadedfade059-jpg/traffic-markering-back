package ru.trafficmarkering.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.repository.SeriesStep;

import java.util.List;
import java.util.UUID;

/** Числа для дашборда и ежедневного отчёта. Идентификаторы людей, профили и ссылки на ролики не выгружаются. */
public record VideoAnalyticsDTO(
        @Schema(description = "Начало периода включительно. Отсутствует для всего времени") String from,
        @Schema(description = "Конец периода не включительно") String to,
        String timeZone,
        SeriesStep step,
        @Schema(description = "Активные привязки сейчас в текущем режиме интеграции") long activeAccounts,
        @Schema(description = "Из активных привязок впервые подключены в выбранном периоде") long newAccounts,
        @Schema(description = "Уникальные владельцы активных привязок на всех площадках") long activeOwners,
        long activeCampaigns,
        VideoMetrics total,
        List<PlatformRow> platforms,
        List<CampaignRow> campaigns,
        List<VideoPoint> points
) {
    @Schema(description = "Ролики по времени отправки на модерацию. Статусы, просмотры и начисления на момент отчёта")
    public record VideoMetrics(
            long submitted,
            long creators,
            long pending,
            @Schema(description = "Одобрены и завершены, включая одобренные со снижением") long approved,
            @Schema(description = "Из одобренных со снижением выплаты") long reduced,
            long rejected,
            @Schema(description = "Суммарные просмотры всех поданных роликов") long views,
            long approvedViews,
            @Schema(description = "Начислено по этим роликам в центах USD") long accruedKopecks
    ) {
        public static final VideoMetrics ZERO = new VideoMetrics(0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    public record PlatformRow(Platform platform, long activeAccounts, long newAccounts, long activeOwners,
                              VideoMetrics metrics) {
    }

    public record CampaignRow(UUID campaignId, String title, CampaignStatus status, VideoMetrics metrics) {
    }

    public record VideoPoint(String from, String to, VideoMetrics metrics) {
    }
}
