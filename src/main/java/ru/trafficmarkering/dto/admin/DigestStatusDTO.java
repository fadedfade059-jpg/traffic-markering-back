package ru.trafficmarkering.dto.admin;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Только подписка текущего администратора. reportDay относится к штатной сводке, а не к запросам вручную. */
public record DigestStatusDTO(String botUsername, String recipient, String pendingRecipient,
                              UUID pendingId, Instant expiresAt, boolean connected,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate reportDay,
                              DeliveryStatus deliveryStatus, int attempts,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) Instant retryAt) {

    public enum DeliveryStatus { NONE, SENT, UNCONFIRMED, UNKNOWN }

    public static DigestStatusDTO inactive(String botUsername, String pendingRecipient, UUID pendingId, Instant expiresAt) {
        return new DigestStatusDTO(botUsername, null, pendingRecipient, pendingId, expiresAt,
                false, null, DeliveryStatus.NONE, 0, null);
    }

    public static DigestStatusDTO active(String botUsername, String recipient, LocalDate day,
                                         int attempts, Instant retryAt) {
        // claim устанавливает retry_at ещё до вызова Telegram. Только sent снимает его для этой даты.
        // После последней попытки retry_at может остаться, хотя автоматического повтора уже не будет.
        DeliveryStatus delivery = DeliveryStatus.UNKNOWN;
        if (day == null && attempts == 0 && retryAt == null) {
            delivery = DeliveryStatus.NONE;
        } else if (day != null && attempts > 0) {
            delivery = retryAt == null ? DeliveryStatus.SENT : DeliveryStatus.UNCONFIRMED;
        }
        return new DigestStatusDTO(botUsername, recipient, null, null, null,
                true, day, delivery, attempts, retryAt);
    }
}
