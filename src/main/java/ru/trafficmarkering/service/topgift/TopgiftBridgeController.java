package ru.trafficmarkering.service.topgift;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

import static ru.trafficmarkering.service.topgift.TopgiftRegistry.*;

@Hidden
@RestController
@RequestMapping("/api/integrations/topgift")
class TopgiftBridgeController {

    private static final int MAX_BYTES = 4096;
    private final TopgiftSettings settings;
    private final TopgiftRegistry registry;
    private final ObjectReader reader;

    TopgiftBridgeController(TopgiftSettings settings, TopgiftRegistry registry, ObjectMapper json) {
        this.settings = settings;
        this.registry = registry;
        this.reader = json.readerFor(Request.class).with(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping("/check")
    ResponseEntity<?> check(HttpServletRequest request) throws IOException {
        return handle(request, false);
    }

    @PostMapping("/claim")
    ResponseEntity<?> claim(HttpServletRequest request) throws IOException {
        return handle(request, true);
    }

    private ResponseEntity<?> handle(HttpServletRequest request, boolean submit) throws IOException {
        // Проверяем отдельный ключ до чтения тела. Боту достаточно девяти идентификаторов и дат.
        if (!settings.authorized(request.getHeader("X-Topgift-Key"))) return ResponseEntity.status(401).build();
        byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) return ResponseEntity.status(413).build();
        try {
            Request batch = reader.readValue(body);
            return response(batch == null ? Result.INVALID : registry.fromBot(batch, submit));
        } catch (JsonProcessingException e) {
            return response(Result.INVALID);
        }
    }

    @ExceptionHandler(Conflict.class)
    ResponseEntity<?> conflict(Conflict e) {
        return response(e.result);
    }

    private ResponseEntity<?> response(Result result) {
        int status = switch (result) {
            case AVAILABLE, CLAIMED -> 200;
            case DUPLICATE, REQUEST_MISMATCH -> 409;
            case INVALID, EXPIRED -> 422;
        };
        return ResponseEntity.status(status).body(Map.of("status", result));
    }
}
