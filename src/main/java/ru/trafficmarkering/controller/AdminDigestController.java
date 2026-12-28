package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
import ru.trafficmarkering.dto.admin.DigestInviteDTO;
import ru.trafficmarkering.dto.admin.DigestStatusDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.DigestRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.moderation.ModerationDigest;
import ru.trafficmarkering.service.moderation.ModerationTelegram;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin/analytics/digest")
@RequiredArgsConstructor
@Tag(name = "AdminDigest")
@SecurityRequirement(name = "Bearer")
public class AdminDigestController {

    private final CurrentUserService users;
    private final DigestRepository subscriptions;
    private final ModerationDigest digest;
    private final ModerationTelegram telegram;

    @Operation(summary = "Получатель ежедневной сводки текущего администратора")
    @GetMapping
    public DigestStatusDTO digestStatus() {
        return subscriptions.status(users.require(Role.ADMIN).getId(), telegram.username());
    }

    @Operation(summary = "Одноразовая ссылка в бот модерации на 10 минут")
    @PostMapping("/start")
    public DigestInviteDTO startDigest() {
        return digest.invite(users.require(Role.ADMIN).getId());
    }

    @Operation(summary = "Подтвердить личный чат после проверки получателя")
    @PostMapping("/confirm/{id}")
    public DigestStatusDTO confirmDigest(@PathVariable("id") UUID id) {
        long owner = users.require(Role.ADMIN).getId();
        try {
            if (!subscriptions.confirm(owner, id)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Привязка устарела. Создайте новую ссылку.");
            }
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Этот чат уже получает сводку. Для отключения отправьте /digest_off в бот.");
        }
        return subscriptions.status(owner, telegram.username());
    }

    public record SendDigestRequest(LocalDate from, LocalDate to) {}

    @Operation(summary = "Отправить в свой подтверждённый Telegram сводку за 1–365 дней по Москве включительно")
    @PostMapping("/send")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void sendDigest(@RequestBody SendDigestRequest request) {
        digest.sendRequested(users.require(Role.ADMIN).getId(), request.from(), request.to());
    }

    @Operation(summary = "Отключить свою сводку или отменить привязку")
    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void disableDigest() {
        subscriptions.disable(users.require(Role.ADMIN).getId());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handle(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("message", e.getReason() == null ? "Ошибка запроса" : e.getReason()));
    }
}
