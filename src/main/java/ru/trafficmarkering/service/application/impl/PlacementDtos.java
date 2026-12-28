package ru.trafficmarkering.service.application.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.brand.BrandBilling;
import ru.trafficmarkering.dto.application.ApplicationDTO;
import ru.trafficmarkering.dto.placement.ApplicationPlacementDTO;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.service.storage.FileStorage;

/**
 * Файлы креатора в DTO отклика: запись статистики ролика и блок «ссылка и промокод» с доказательствами —
 * всё отдаётся временными ссылками хранилища.
 */
@Component
@RequiredArgsConstructor
class PlacementDtos {

    private final FileStorage fileStorage;

    ApplicationDTO forBrandModeration(ApplicationDTO dto, Application work, BrandBilling.ModerationItem item) {
        boolean eligible = !work.fraudStatus().blocksAccrual();
        long video = eligible ? BrandBilling.videoReward(work) : 0L;
        long bonus = eligible ? item.bonus() : 0L;
        var snapshot = work.getBillingSnapshot();
        var preview = new ApplicationDTO.BrandPreview(video, bonus, Math.addExact(video, bonus),
                work.getTermsMaxRewardKopecks(), work.getTermsMinViews(), work.getTermsMaxViews(),
                work.billingViewsValue(), work.getSubmittedAt() == null ? null : work.getSubmittedAt().toString(),
                item.originalKey()==null?null:fileStorage.presignedUrl(item.originalKey()),work.getBrandTaskId(),work.getPlatform().name(),work.getVideoKey(),
                snapshot==null ? "UNKNOWN" : snapshot.getSource().name(),
                snapshot==null ? null : snapshot.getViews(),
                snapshot==null ? null : snapshot.getCapturedAt().toString(),
                work.getVideoPublishedAt()==null ? null : work.getVideoPublishedAt().toString(),item.proofConfirmed(),
                item.proofVersion(),item.legacyProofRequired(),item.proofIssue());
        return attachBrandProof(dto.withBrandPreview(preview),item.effectiveProofKey());
    }

    ApplicationDTO attachBrandProof(ApplicationDTO dto, String proofKey) {
        return proofKey == null ? dto
                : dto.withStatsRecording(fileStorage.presignedUrl(proofKey));
    }

    ApplicationDTO attach(ApplicationDTO source, Application application) {
        // Для бренд-заявок материал подписываем отдельно только автору и в активной очереди проверки.
        if (application.isBrandSubmission()) return source;
        ApplicationDTO dto = application.getStatsRecordingKey() == null ? source
                : source.withStatsRecording(fileStorage.presignedUrl(application.getStatsRecordingKey()));
        Campaign campaign = application.getCampaign();
        if (campaign == null || !campaign.paysBySnapshot()) {
            return dto;
        }
        return dto.withPlacement(ApplicationPlacementDTO.from(application, campaign,
                fileStorage.presignedUrl(application.link().getProofKey()),
                fileStorage.presignedUrl(application.promo().getProofKey())));
    }
}
