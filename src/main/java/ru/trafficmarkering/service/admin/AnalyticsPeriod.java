package ru.trafficmarkering.service.admin;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;

/** Скользящий период дашборда. Отсутствие фильтра означает всё время. */
public final class AnalyticsPeriod {

    private AnalyticsPeriod() {
    }

    public static Instant start(Integer days, Instant now) {
        if (days == null) {
            return null;
        }
        if (days < 1 || days > 365) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Период — от 1 до 365 дней");
        }
        return now.minus(Duration.ofDays(days));
    }
}
