package ru.trafficmarkering.service.application.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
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

    ApplicationDTO attach(ApplicationDTO source, Application application) {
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
