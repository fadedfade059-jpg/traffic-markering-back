package ru.trafficmarkering.dto.admin;

import java.time.Instant;

public record DigestInviteDTO(String url, Instant expiresAt) {
}
