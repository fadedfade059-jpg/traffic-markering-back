package ru.trafficmarkering.service.application.video;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.social.SocialAccount;
import ru.trafficmarkering.repository.GetterSocialAccount;
import ru.trafficmarkering.service.scrape.ScrapeVideo;
import ru.trafficmarkering.service.social.SocialIntegration;

import java.util.List;

/**
 * Под флагом ScrapeCreators ролик должен быть выложен с одного из привязанных аккаунтов креатора.
 * В режиме OAuth правило выключено: TikTok и Instagram по токену креатора чужие ролики и так не отдают.
 */
@RequiredArgsConstructor
class PublishedByCreatorRule implements VideoRule {

    private final SocialIntegration socialIntegration;
    private final GetterSocialAccount getterSocialAccount;

    @Override
    public boolean appliesTo(Campaign campaign) {
        return socialIntegration.scrape();
    }

    @Override
    public void check(SubmittedVideo video) {
        if (!video.scrapeConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Проверка роликов ещё не настроена, напишите в поддержку");
        }
        List<SocialAccount> accounts = getterSocialAccount
                .getAllActiveByUserIdAndPlatform(video.creator().getId(), video.platform());
        ScrapeVideo scraped = video.scraped().orElseThrow();
        boolean owned = accounts.stream()
                .anyMatch(account -> scraped.publishedBy(account.getExternalId(), account.getUsername()));
        if (!owned) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ролик выложен с аккаунта " + scraped.authorLabel()
                            + ", а он не привязан к вашему профилю. Привяжите его и подайте ролик ещё раз");
        }
    }
}
