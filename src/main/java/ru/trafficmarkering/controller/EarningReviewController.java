package ru.trafficmarkering.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.trafficmarkering.dto.earnings.EarningRestoreRequest;
import ru.trafficmarkering.dto.earnings.EarningReviewDTO;
import ru.trafficmarkering.service.earnings.EarningsService;

import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping({
        "/api/admin/fraud/applications/{id}/earnings",
        "/api/superadmin/applications/{id}/earnings" // Совместимость с предыдущим клиентом супер-админа
})
public class EarningReviewController {
    private final EarningsService service;

    @GetMapping
    public EarningReviewDTO previewEarning(@PathVariable UUID id, @RequestParam UUID campaignId) {
        return service.reviewEarning(id, campaignId, null);
    }

    @PostMapping("/restore")
    public EarningReviewDTO restoreEarning(@PathVariable UUID id, @RequestParam UUID campaignId,
                                           @RequestBody EarningRestoreRequest request) {
        return service.restoreEarning(id, campaignId, request);
    }

    @PostMapping
    public EarningReviewDTO confirmEarning(@PathVariable UUID id, @RequestParam UUID campaignId,
                                           @RequestBody EarningReviewDTO confirmation) {
        return service.reviewEarning(id, campaignId, confirmation);
    }
}
