package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.admin.DashboardOverviewDTO;
import ru.trafficmarkering.service.admin.DashboardOverviewService;

import java.util.Map;

@Hidden
@RestController
@RequiredArgsConstructor
public class DashboardOverviewController {

    private final DashboardOverviewService overview;

    @GetMapping("/api/superadmin/dashboard/overview")
    public DashboardOverviewDTO overview(@RequestParam(required = false) Integer days) {
        return overview.dashboard(days);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message",
                e.getReason() == null ? "Ошибка запроса" : e.getReason()));
    }
}
