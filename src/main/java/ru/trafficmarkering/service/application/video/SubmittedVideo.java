package ru.trafficmarkering.service.application.video;

import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.service.http.ShortLinkResolver;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsException;
import ru.trafficmarkering.service.scrape.ScrapeVideo;
import ru.trafficmarkering.util.VideoUrls;

import java.util.Optional;

/**
 * Ролик, который сейчас идёт по цепочке. Всё, что про него узнаём, считается один раз и по требованию:
 * площадка — по ссылке, полная ссылка — разворотом короткой, данные с площадки (автор, длина, просмотры) —
 * одним запросом в ScrapeCreators на все правила, и только если до них дошло.
 * В режиме OAuth в ScrapeCreators не ходим вовсе, даже если ключ задан (им пользуется бот модерации):
 * подача не должна зависеть от чужого сервиса, а просмотры для денег там снимает OAuth-провайдер.
 */
@Log4j2
class SubmittedVideo {

    private final VideoSubmission submission;
    private final ShortLinkResolver shortLinkResolver;
    private final ScrapeCreatorsApi scrapeCreatorsApi;
    private final boolean scrapeMode;

    private Platform platform;
    private String videoUrl;
    private Optional<ScrapeVideo> scraped;

    SubmittedVideo(VideoSubmission submission, ShortLinkResolver shortLinkResolver,
                   ScrapeCreatorsApi scrapeCreatorsApi, boolean scrapeMode) {
        this.submission = submission;
        this.shortLinkResolver = shortLinkResolver;
        this.scrapeCreatorsApi = scrapeCreatorsApi;
        this.scrapeMode = scrapeMode;
    }

    Campaign campaign() {
        return submission.campaign();
    }

    User creator() {
        return submission.creator();
    }

    Application application() {
        return submission.application();
    }

    Platform platform() {
        if (platform == null) {
            platform = VideoUrls.detectPlatform(submission.videoUrl());
            if (platform == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Не удалось определить площадку по ссылке: принимаются ролики YouTube, TikTok и Instagram");
            }
        }
        return platform;
    }

    /**
     * Короткие ссылки (vm.tiktok.com, youtu.be в редиректе) разворачиваем до полной:
     * иначе один и тот же ролик под двумя ссылками пройдёт как два разных.
     * Площадка недоступна — работаем с тем, что прислали.
     */
    String videoUrl() {
        if (videoUrl == null) {
            String raw = submission.videoUrl();
            boolean identified = switch (platform()) {
                case TIKTOK -> VideoUrls.tiktokVideoId(raw) != null;
                case YOUTUBE_SHORTS -> VideoUrls.youtubeVideoId(raw) != null;
                default -> true;
            };
            videoUrl = identified ? raw : shortLinkResolver.resolve(raw);
        }
        return videoUrl;
    }

    String videoKey() {
        return VideoUrls.videoKey(platform(), videoUrl());
    }

    boolean scrapeConfigured() {
        return scrapeCreatorsApi.isConfigured();
    }

    /**
     * Публичные данные ролика из ScrapeCreators. Режим OAuth или ключа нет — пусто: правило само решает,
     * пропустить ли ролик.
     * Ролик не открылся — это ошибка креатора (400), сбой ScrapeCreators — 502.
     */
    Optional<ScrapeVideo> scraped() {
        if (scraped == null) {
            scraped = scrapeMode && scrapeCreatorsApi.isConfigured() ? Optional.of(fetch()) : Optional.empty();
        }
        return scraped;
    }

    private ScrapeVideo fetch() {
        try {
            return scrapeCreatorsApi.video(platform(), videoUrl());
        } catch (ScrapeCreatorsException e) {
            if (e.badInput()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Не разобрали ссылку на ролик " + platform().getDescription()
                                + ": вставьте ссылку на сам ролик, а не на профиль, клип или подборку");
            }
            if (e.notFound() || e.status() == 422) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Не открыли ролик по ссылке: проверьте, что он опубликован и доступен всем");
            }
            log.warn("ScrapeCreators не отдал ролик {}: {}", videoUrl(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Не удалось проверить ролик, попробуйте через пару минут");
        }
    }
}
