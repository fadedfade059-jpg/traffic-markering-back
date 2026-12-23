package ru.trafficmarkering.dto.admin;

import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.model.campaign.Campaign;

import java.util.UUID;

/** Короткая строка списка «Все офферы». */
public record SuperAdminCampaignDTO(
        UUID id,
        String publicId,
        String title,
        String organizationName,
        String customerName,
        String status,
        String statusDescription,
        long remainingKopecks,
        boolean budgetExhausted
) {
    public static SuperAdminCampaignDTO from(Campaign campaign, String customerName) {
        return new SuperAdminCampaignDTO(campaign.getId(), campaign.getPublicId(), campaign.getTitle(),
                campaign.getOrganizationName(), customerName, campaign.getStatus().name(),
                CampaignDTO.statusDescription(campaign), campaign.remainingKopecks(), campaign.budgetExhausted());
    }
}
