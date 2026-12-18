package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.ModerationTrialAccess;
import ru.trafficmarkering.dto.moderation.ModerationTrialDTO;
import ru.trafficmarkering.dto.moderation.ModerationTrialRequest;
import ru.trafficmarkering.service.moderation.ModerationTrialService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping(ModerationTrialAccess.PATH)
@Tag(name = "SuperAdminModerators")
@SecurityRequirement(name = "Bearer")
@RequiredArgsConstructor
public class ModerationTrialController {

    private final ModerationTrialService trials;

    @Operation(summary = "Отправить тестовый ролик выбранному менеджеру без начислений")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ModerationTrialDTO submitTrial(@Valid @RequestBody ModerationTrialRequest request) {
        return trials.submit(request);
    }

    @Operation(summary = "Последние тестовые заявки текущего пользователя")
    @GetMapping
    public List<ModerationTrialDTO> listTrials() {
        return trials.recent();
    }

    @Operation(summary = "Отозвать свою активную тестовую заявку")
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelTrial(@PathVariable("id") long id) {
        trials.cancel(id);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("message", e.getReason() == null ? "Ошибка запроса" : e.getReason()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleValidation(MethodArgumentNotValidException e) {
        var error = e.getBindingResult().getFieldError();
        return ResponseEntity.badRequest().body(Map.of("message",
                error == null || error.getDefaultMessage() == null ? "Проверьте поля заявки" : error.getDefaultMessage()));
    }
}
