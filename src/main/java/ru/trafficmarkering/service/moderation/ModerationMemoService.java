package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.moderation.ModerationMemoDTO;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.repository.GetterCampaign;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ModerationMemoService {

    private final GetterCampaign campaigns;

    @Transactional(readOnly = true)
    public ModerationMemoDTO get(UUID campaignId) {
        Campaign campaign = campaigns.getById(campaignId).orElseThrow(ModerationMemoService::notFound);
        return new ModerationMemoDTO(campaign.getModerationMemo());
    }

    @Transactional
    public ModerationMemoDTO update(UUID campaignId, ModerationMemoDTO request) {
        Campaign campaign = campaigns.getByIdForUpdate(campaignId).orElseThrow(ModerationMemoService::notFound);
        String memo = request.memo();
        campaign.setModerationMemo(memo == null || memo.isBlank() ? null : memo.strip());
        return new ModerationMemoDTO(campaign.getModerationMemo());
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Объявление не найдено");
    }
}
