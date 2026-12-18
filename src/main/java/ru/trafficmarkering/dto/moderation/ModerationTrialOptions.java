package ru.trafficmarkering.dto.moderation;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "Доступ к тестовой подаче и подключённые получатели без данных рабочих заявок")
public record ModerationTrialOptions(boolean allowed, boolean botEnabled, String botUsername,
                                     List<Recipient> moderators) {
    public record Recipient(String username, boolean busy) {
    }
}
