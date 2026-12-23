package ru.trafficmarkering.service.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.dto.admin.SuperAdminCampaignDTO;
import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.SuperAdminCampaignRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignService;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SuperAdminCampaignService {
    private final CurrentUserService currentUser;
    private final SuperAdminCampaignRepository repository;
    private final CampaignService campaigns;

    public List<SuperAdminCampaignDTO> list() {
        currentUser.require(Role.SUPER_ADMIN);
        return repository.list();
    }

    /** Получаем и черновики, не открывая их на публичной доске и не создавая отклик. */
    public CampaignDTO creatorPreview(UUID id) {
        currentUser.require(Role.SUPER_ADMIN);
        return campaigns.getById(id).withoutPromoMaterials();
    }
}
