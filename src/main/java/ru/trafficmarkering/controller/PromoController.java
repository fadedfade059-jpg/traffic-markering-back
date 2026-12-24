package ru.trafficmarkering.controller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.service.promo.PromoAdmin;
import ru.trafficmarkering.service.promo.PromoAnalytics;
import ru.trafficmarkering.service.promo.PromoService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class PromoController {
    private final PromoAdmin admin;
    private final PromoAnalytics analytics;
    private final PromoService service;
    public record Apply(@NotBlank @Size(max=18) String code, boolean fromLink) {}
    public record Pause(@NotNull Boolean paused) {}
    public record Decision(@NotNull Boolean approve) {}

    @GetMapping("/promos/me")
    public PromoService.Benefit mine() { return service.mine(); }

    @PostMapping("/promos/apply")
    public PromoService.Benefit apply(@Valid @RequestBody Apply body) {
        return service.apply(body.code(),body.fromLink());
    }

    @GetMapping("/admin/promos")
    public List<PromoAdmin.Item> all() { return admin.list(); }

    @PostMapping("/admin/promos")
    public PromoAdmin.Item create(@Valid @RequestBody PromoAdmin.Create body) { return admin.create(body); }

    @PostMapping("/admin/promos/{code}/pause")
    public PromoAdmin.Item pause(@PathVariable String code,@Valid @RequestBody Pause body) {
        return admin.pause(code,body.paused());
    }

    @PostMapping("/admin/promos/{code}/reviews/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decide(@PathVariable String code,@PathVariable long id,@Valid @RequestBody Decision body) {
        admin.review(code,id,body.approve());
    }

    @GetMapping("/admin/promos/{code}")
    public PromoAnalytics.Report report(@PathVariable String code,@RequestParam(defaultValue="30") int days) {
        return analytics.report(code,days);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String,String>> failure(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message",
                error.getReason()==null?"Действие недоступно.":error.getReason()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String,String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("message","Проверьте код, срок, аудиторию и лимиты акции."));
    }
}
