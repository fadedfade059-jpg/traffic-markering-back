package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.admin.TrafficLinkDTO;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.studio.telegram.StudioBotInfo;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequiredArgsConstructor
@Tag(name = "TrafficLinks", description = "Именные ссылки на главную страницу и статистика переходов")
public class TrafficLinkController {

    private static final String ADMIN = "/api/admin/traffic-links";
    private static final Pattern PREVIEW = Pattern.compile(
            "telegrambot|twitterbot|facebookexternalhit|vkshare|googlebot|bingbot|whatsapp/|slackbot|discordbot|crawler|spider|preview",
            Pattern.CASE_INSENSITIVE);

    private final TrafficLinkService links;
    private final StudioBotInfo studio;

    public record CreateTrafficLinkRequest(String name) {}
    public record SetTrafficLinkEnabledRequest(@NotNull Boolean enabled) {}
    public record TrafficVisitRequest(@NotNull UUID eventId) {}

    @Operation(summary = "Переходы по источникам, подтверждённые регистрации и действия привлечённых пользователей",
            security = @SecurityRequirement(name = "Bearer"))
    @GetMapping(ADMIN)
    public List<TrafficLinkDTO> listTrafficLinks(@RequestParam(required = false) Integer days) {
        List<TrafficLinkDTO> sources = links.list(days);
        String username = studio.knownUsername();
        return sources.stream().map(source -> source.withBot(username)).toList();
    }

    @Operation(summary = "Создать именную ссылку", security = @SecurityRequirement(name = "Bearer"))
    @PostMapping(ADMIN)
    @ResponseStatus(HttpStatus.CREATED)
    public TrafficLinkDTO createTrafficLink(@RequestBody CreateTrafficLinkRequest request) {
        return links.create(request.name()).withBot(studio.knownUsername());
    }

    @Operation(summary = "Приостановить или возобновить подсчёт переходов",
            security = @SecurityRequirement(name = "Bearer"))
    @PatchMapping(ADMIN + "/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setTrafficLinkEnabled(@PathVariable String code, @Valid @RequestBody SetTrafficLinkEnabledRequest request) {
        links.setEnabled(code, request.enabled());
    }

    @Operation(summary = "Отметить открытие страницы, один случайный eventId на открытие",
            description = "X-Offer-Visit: accepted — переход сохранён, ignored — сохранить прежний выбор")
    @PostMapping(value = "/api/public/traffic-links/{code}/visit", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public ResponseEntity<Void> recordTrafficVisit(@PathVariable String code, @Valid @RequestBody TrafficVisitRequest request,
                                                   HttpServletRequest http) {
        // Клиенту важно только подтверждение записи. Причины пропуска не различаем.
        String agent = http.getHeader(HttpHeaders.USER_AGENT);
        boolean accepted = http.getHeader("Sec-Purpose") == null && http.getHeader("Purpose") == null
                && (agent == null || !PREVIEW.matcher(agent).find())
                && links.acceptBrowserVisit(code, request.eventId());
        return ResponseEntity.noContent().header("X-Offer-Visit", accepted ? "accepted" : "ignored").build();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("message", e.getReason() == null ? "Ошибка запроса" : e.getReason()));
    }
}
