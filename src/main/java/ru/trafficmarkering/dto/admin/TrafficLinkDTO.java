package ru.trafficmarkering.dto.admin;

import java.time.Instant;

/** Считаем открытия ссылки, а не уникальных пользователей. */
public record TrafficLinkDTO(String code, String name, boolean enabled, Instant createdAt,
                             long totalVisits, long periodVisits) {
}
