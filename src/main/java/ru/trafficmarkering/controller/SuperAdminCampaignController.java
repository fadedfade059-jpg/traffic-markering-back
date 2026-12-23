package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.trafficmarkering.dto.admin.SuperAdminCampaignDTO;
import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.service.admin.SuperAdminCampaignService;

import java.util.List;
import java.util.UUID;

@Hidden
@RestController
@RequestMapping("/api/superadmin/campaigns")
@RequiredArgsConstructor
public class SuperAdminCampaignController {

    private final SuperAdminCampaignService campaigns;

    @GetMapping
    public List<SuperAdminCampaignDTO> list() {
        return campaigns.list();
    }

    @GetMapping("/{id}/creator-preview")
    public CampaignDTO creatorPreview(@PathVariable("id") UUID id) {
        return campaigns.creatorPreview(id);
    }
}
