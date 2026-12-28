package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import ru.trafficmarkering.service.moderation.PayoutWalletLinks;

import java.util.UUID;

@Hidden
@RestController
@RequiredArgsConstructor
public class PayoutWalletController {
    private final PayoutWalletLinks links;

    @GetMapping(PayoutWalletLinks.PATH + "{ticket}")
    public ResponseEntity<Void> open(@PathVariable UUID ticket, jakarta.servlet.http.HttpServletRequest request) {
        if (!"GET".equals(request.getMethod())) return ResponseEntity.noContent().build();
        var destination = links.consume(ticket);
        if (destination.isEmpty()) return ResponseEntity.status(HttpStatus.GONE).cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.status(HttpStatus.FOUND).location(destination.get())
                .cacheControl(CacheControl.noStore()).header("Referrer-Policy", "no-referrer").build();
    }
}
