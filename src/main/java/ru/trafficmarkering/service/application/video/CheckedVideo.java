package ru.trafficmarkering.service.application.video;

import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.Platform;

/** Ролик, прошедший проверку: площадка, полная ссылка (короткая развёрнута) и ключ для поиска дублей. */
public record CheckedVideo(Platform platform, String videoUrl, String videoKey) {

    /** Прописывает ролик в отклик. Статус не трогает. */
    public void applyTo(Application application) {
        application.setPlatform(platform);
        application.setVideoUrl(videoUrl);
        application.setVideoKey(videoKey);
    }
}
