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
import ru.trafficmarkering.dto.admin.VideoAnalyticsDTO;
import ru.trafficmarkering.repository.SeriesStep;
import ru.trafficmarkering.service.admin.VideoAnalyticsService;

import java.util.Map;

@RestController
@RequiredArgsConstructor
public class VideoAnalyticsController {

    private final VideoAnalyticsService analytics;

    @GetMapping("/api/admin/analytics/videos")
    @Operation(summary = "Привязки и подача роликов по офферам, площадкам и периодам",
            description = "Последние 1–365 суток или всё время без days. Даты группируются в часовом поясе tz.",
            security = @SecurityRequirement(name = "Bearer"))
    public VideoAnalyticsDTO videoAnalytics(@RequestParam(required = false) Integer days,
                                            @RequestParam(defaultValue = "DAY") SeriesStep step,
                                            @RequestParam(defaultValue = "UTC") String tz) {
        return analytics.dashboard(days, step, tz);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message",
                e.getReason() == null ? "Ошибка запроса" : e.getReason()));
    }
}
