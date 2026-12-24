package ru.trafficmarkering.controller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.service.admin.TopUpAddressService;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/superadmin/top-up-address")
@RequiredArgsConstructor
public class TopUpAddressController {
    private final TopUpAddressService addresses;

    public record Request(String address, @NotNull @PositiveOrZero Long expectedVersion) {}
    public record Confirm(@NotNull UUID challengeId, String address, @NotNull @PositiveOrZero Long expectedVersion,
                          String code) {}

    @GetMapping
    public TopUpAddressService.State current() {
        return addresses.get();
    }

    @PostMapping("/request")
    public TopUpAddressService.Challenge request(@Valid @RequestBody Request body) {
        return addresses.request(body.address(), body.expectedVersion());
    }

    @PostMapping("/confirm")
    public TopUpAddressService.State confirm(@Valid @RequestBody Confirm body) {
        return addresses.confirm(body.challengeId(), body.address(), body.expectedVersion(), body.code());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> failure(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message", error.getReason()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("message", "Проверьте данные запроса"));
    }
}
