package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import ru.trafficmarkering.service.auth.CurrentUserService;
import java.util.*;

@RestController
@RequestMapping("/api/brand")
@RequiredArgsConstructor
public class BrandController {
    private final BrandService service;
    private final CurrentUserService current;

    @GetMapping
    public List<Map<String,Object>> list() {
        return service.campaigns(current.require().getId());
    }

    @GetMapping("/{id}")
    public Map<String,Object> get(@PathVariable UUID id) {
        return service.view(current.require().getId(), id);
    }

    @PostMapping("/{id}/{op}")
    public Map<String,Object> action(@PathVariable UUID id, @PathVariable String op,
            @RequestBody Map<String,Object> args) {
        return service.action(current.require().getId(), id, op, args);
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(IllegalArgumentException.class)
    public Map<String,String> invalid(IllegalArgumentException e) {
        return Map.of("message", e.getMessage());
    }

    @ResponseStatus(HttpStatus.CONFLICT)
    @ExceptionHandler(DuplicateKeyException.class)
    public Map<String,String> duplicate() {
        return Map.of("message", "Такая запись уже существует. Обновите список.");
    }
}
