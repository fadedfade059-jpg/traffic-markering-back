package ru.trafficmarkering.service.application.video;

import org.springframework.stereotype.Service;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterSocialAccount;
import ru.trafficmarkering.service.http.ShortLinkResolver;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;
import ru.trafficmarkering.service.social.SocialIntegration;

import java.util.List;

/**
 * Цепочка проверок ролика. Правила идут друг за другом, первое несработавшее останавливает подачу.
 * Порядок — от дешёвых к дорогим: сначала то, что видно по ссылке и в базе, потом то,
 * для чего нужен запрос на площадку (он один на все правила и делается, только если до них дошло).
 * Правила с условием из объявления (длина, просмотры) включаются, только если заказчик это условие задал.
 */
@Service
public class VideoValidationChain implements VideoValidator {

    private final ShortLinkResolver shortLinkResolver;
    private final ScrapeCreatorsApi scrapeCreatorsApi;
    private final SocialIntegration socialIntegration;
    private final List<VideoRule> rules;

    public VideoValidationChain(GetterApplication getterApplication,
                                GetterSocialAccount getterSocialAccount,
                                ShortLinkResolver shortLinkResolver,
                                ScrapeCreatorsApi scrapeCreatorsApi,
                                SocialIntegration socialIntegration) {
        this.shortLinkResolver = shortLinkResolver;
        this.scrapeCreatorsApi = scrapeCreatorsApi;
        this.socialIntegration = socialIntegration;
        this.rules = List.of(
                new AcceptedPlatformRule(),                                          // площадка из объявления
                new ConnectedAccountRule(getterSocialAccount),                       // аккаунт площадки в профиле
                new NotSubmittedBeforeRule(getterApplication),                       // ролик не подан раньше
                new PublishedByCreatorRule(socialIntegration, getterSocialAccount),  // выложен с аккаунта креатора
                new MinDurationRule(),                                               // длина от minVideoSeconds
                new MinViewsRule());                                                 // просмотры от minPaidViews
    }

    @Override
    public CheckedVideo check(VideoSubmission submission) {
        SubmittedVideo video = new SubmittedVideo(submission, shortLinkResolver, scrapeCreatorsApi,
                socialIntegration.scrape());
        for (VideoRule rule : rules) {
            if (rule.appliesTo(submission.campaign())) {
                rule.check(video);
            }
        }
        return new CheckedVideo(video.platform(), video.videoUrl(), video.videoKey());
    }
}
