package ru.trafficmarkering.dto.admin;

import java.time.Instant;
import java.util.UUID;

/** Только подписка текущего администратора. После открытия ссылки нужно сверить получателя на сайте. */
public record DigestStatusDTO(String botUsername, String recipient, String pendingRecipient,
                              UUID pendingId, Instant expiresAt) {
}
