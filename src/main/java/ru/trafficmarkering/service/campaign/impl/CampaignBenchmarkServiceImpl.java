package ru.trafficmarkering.service.campaign.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CampaignProperties;
import ru.trafficmarkering.dto.campaign.CampaignBenchmarkDTO;
import ru.trafficmarkering.dto.campaign.CampaignSegmentDTO;
import ru.trafficmarkering.dto.campaign.CampaignSegmentMetricDTO;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignTopic;
import ru.trafficmarkering.repository.CampaignSegmentStats;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignBenchmarkService;
import ru.trafficmarkering.service.campaign.CampaignTopicService;

import java.util.List;

@Service
@RequiredArgsConstructor
class CampaignBenchmarkServiceImpl implements CampaignBenchmarkService {

    static final long DEFAULT_MEDIAN_RATE_PER_THOUSAND_KOPECKS = 1_75L;
    static final long DEFAULT_MEDIAN_BUDGET_KOPECKS = 1_000_00L;

    /**
     * Меньше трёх соседей — не сегмент: медиана одного-двух объявлений ничего не говорит
     * о рынке, а заодно выдаёт точные условия конкретного конкурента.
     */
    static final int MIN_SEGMENT_CAMPAIGNS = 3;

    private final GetterCampaign getterCampaign;
    private final CampaignTopicService campaignTopicService;
    private final CampaignProperties campaignProperties;
    private final CurrentUserService currentUserService;

    @Override
    @Transactional(readOnly = true)
    public CampaignBenchmarkDTO getBenchmarks() {
        return new CampaignBenchmarkDTO(
                getterCampaign.getMedianRatePerThousandKopecks().orElse(DEFAULT_MEDIAN_RATE_PER_THOUSAND_KOPECKS),
                getterCampaign.getMedianBudgetKopecks().orElse(DEFAULT_MEDIAN_BUDGET_KOPECKS),
                campaignProperties.minBudgetKopecks(),
                campaignTopicService.getPopular());
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignSegmentDTO getSegment(String publicId) {
        boolean guest = !currentUserService.isAuthenticated();
        // Черновик сравнивает со своим сегментом только сам заказчик (или админ) — остальным его как бы нет
        Campaign campaign = getterCampaign.getByPublicId(publicId)
                .filter(found -> found.getStatus() != CampaignStatus.DRAFT || (!guest && ownedByCurrentUser(found)))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Объявление не найдено: " + publicId));
        Long rate = positiveOrNull(campaign.getRatePerThousandKopecks());
        // Гостю общий бюджет объявления не показываем — и в сравнении с сегментом тоже
        Long budget = guest ? null : positiveOrNull(campaign.getBudgetKopecks());
        CampaignTopic topic = campaign.getTopic();
        if (topic == null) {
            return new CampaignSegmentDTO(null, null, 0L, false, MIN_SEGMENT_CAMPAIGNS,
                    new CampaignSegmentMetricDTO(rate, null, null, null),
                    new CampaignSegmentMetricDTO(budget, null, null, null),
                    null, null);
        }
        CampaignSegmentStats stats = getterCampaign.getSegmentStats(topic.getCode(), campaign.getPublicId(),
                rate != null ? rate : 0L, budget != null ? budget : 0L);
        boolean comparable = stats.campaigns() >= MIN_SEGMENT_CAMPAIGNS;
        // Средняя — по другим заказчикам, без этого объявления: иначе оно сравнивается само с собой
        Long marketRate = campaignTopicService.withAverages(List.of(topic), campaign.getPublicId())
                .getFirst().averageRatePerThousandKopecks();
        return new CampaignSegmentDTO(
                topic.getCode(),
                topic.getName(),
                stats.campaigns(),
                comparable,
                MIN_SEGMENT_CAMPAIGNS,
                metric(rate, stats.medianRatePerThousandKopecks(), stats.lowerRate(), stats.campaigns(), comparable),
                budget == null ? new CampaignSegmentMetricDTO(null, null, null, null)
                        : metric(budget, stats.medianBudgetKopecks(), stats.lowerBudget(), stats.campaigns(), comparable),
                marketRate,
                diffPercent(rate, marketRate));
    }

    private static CampaignSegmentMetricDTO metric(Long value, Long median, long lower, long campaigns,
                                                   boolean comparable) {
        if (!comparable) {
            return new CampaignSegmentMetricDTO(value, null, null, null);
        }
        return new CampaignSegmentMetricDTO(value, median, diffPercent(value, median),
                value != null ? (int) Math.round(lower * 100.0 / campaigns) : null);
    }

    /** Округляем как фронт в мастере: 180 против 150 — «+20%», 120 против 150 — «−20%». */
    static Integer diffPercent(Long value, Long base) {
        if (value == null || base == null || base <= 0) {
            return null;
        }
        return (int) Math.round((value - base) * 100.0 / base);
    }

    private static Long positiveOrNull(Long value) {
        return value != null && value > 0 ? value : null;
    }

    private boolean ownedByCurrentUser(Campaign campaign) {
        User user = currentUserService.require();
        return user.getRole().isAdmin()
                || (campaign.getCustomer() != null && user.getId().equals(campaign.getCustomer().getId()));
    }
}
