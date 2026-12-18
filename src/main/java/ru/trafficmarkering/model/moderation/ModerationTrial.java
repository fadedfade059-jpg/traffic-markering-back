package ru.trafficmarkering.model.moderation;

import ru.trafficmarkering.model.application.Platform;

import java.util.UUID;

/** Снимок для проверки бота. Не становится откликом даже при одобрении. */
public record ModerationTrial(UUID campaignId, String campaignTitle, String memo, String contentTopic,
                              String videoUrl, Platform platform, String statsRecordingKey, Long views,
                              long rateKopecks, long payoutKopecks) {
}
