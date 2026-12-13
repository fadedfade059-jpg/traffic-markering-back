package ru.trafficmarkering.service.application.video;

import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.service.scrape.ScrapeVideo;

import java.time.Duration;

/**
 * Объявление задало минимальную длину (minVideoSeconds) — ролик короче не принимаем.
 * Длину берём из ScrapeCreators; режим OAuth, нет ключа или площадка длину не отдала — пропускаем ролик,
 * длину тогда сверяет модератор.
 */
@Log4j2
class MinDurationRule implements VideoRule {

    @Override
    public boolean appliesTo(Campaign campaign) {
        return campaign.getMinVideoSeconds() != null && campaign.getMinVideoSeconds() > 0;
    }

    @Override
    public void check(SubmittedVideo video) {
        Duration duration = video.scraped().map(ScrapeVideo::duration).orElse(null);
        if (duration == null) {
            log.warn("Длина ролика {} неизвестна, минимум объявления {} не проверен",
                    video.videoUrl(), video.campaign().getId());
            return;
        }
        int min = video.campaign().getMinVideoSeconds();
        // 29,6 с при минимуме 30 — площадка округляет, креатор видит «0:30»: такой ролик не режем
        if (Math.round(duration.toMillis() / 1000.0) < min) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ролик длится " + VideoFormat.seconds(duration.toMillis() / 1000)
                            + ", а объявление принимает ролики от " + VideoFormat.seconds(min));
        }
    }
}
