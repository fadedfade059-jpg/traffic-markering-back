package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ru.trafficmarkering.service.auth.SourceAnalytics;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/profile/source-analytics")
@Tag(name = "SourceAnalytics", description = "Настройки аналитики источника регистрации")
@SecurityRequirement(name = "Bearer")
public class SourceAnalyticsController {

    private final SourceAnalytics analytics;

    @Operation(summary = "Учитывается ли моя регистрация в статистике источника")
    @GetMapping
    public boolean sourceAnalyticsEnabled() {
        return analytics.enabled();
    }

    @Operation(summary = "Отозвать согласие и удалить связь аккаунта с источником")
    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeSourceAnalytics() {
        analytics.revoke();
    }
}
