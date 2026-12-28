package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO;
import ru.trafficmarkering.service.admin.ReferralAnalytics;

import java.util.Map;

@RestController
@RequiredArgsConstructor
public class ReferralAnalyticsController {
    private final ReferralAnalytics analytics;

    @GetMapping("/api/admin/analytics/referrals")
    @Operation(summary = "Приглашения, первые целевые действия и начисления за период",
            security = @SecurityRequirement(name = "Bearer"))
    public ReferralAnalyticsDTO referrals(@RequestParam(required = false) Integer days) {
        return analytics.dashboard(days);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handle(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message",
                error.getReason() == null ? "Ошибка запроса" : error.getReason()));
    }
}
