package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Railway переключает трафик только после запуска Spring и применения миграций. */
@Hidden
@RestController
@RequiredArgsConstructor
public class ReadinessController {

    private final ApplicationAvailability availability;

    @GetMapping("/api/public/ready")
    public ResponseEntity<Void> ready() {
        int status = availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC ? 200 : 503;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }
}
