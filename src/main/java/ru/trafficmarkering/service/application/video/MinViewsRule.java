package ru.trafficmarkering.service.application.video;

import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.service.scrape.ScrapeVideo;

/**
 * Объявление платит от minPaidViews просмотров — ролик с меньшим числом не принимаем: просмотры
 * снимаются один раз при подаче, и такой ролик не оплатился бы никогда. Сверяем со всеми просмотрами
 * ролика; оплачиваемых может оказаться меньше (ограничение по репутации, округление) — это решает расчёт.
 * Потолок maxPaidViews ролик не отсекает, он только ограничивает оплату.
 * Работает только в режиме ScrapeCreators: там же снимаются и просмотры для денег. В режиме OAuth
 * источник другой, и сверять с ScrapeCreators нельзя — ролик проходит, порог применит расчёт.
 */
@Log4j2
class MinViewsRule implements VideoRule {

    @Override
    public boolean appliesTo(Campaign campaign) {
        return campaign.getMinPaidViews() != null && campaign.getMinPaidViews() > 0;
    }

    @Override
    public void check(SubmittedVideo video) {
        Long views = video.scraped().map(ScrapeVideo::views).orElse(null);
        if (views == null) {
            log.warn("Просмотры ролика {} неизвестны, минимум объявления {} не проверен",
                    video.videoUrl(), video.campaign().getId());
            return;
        }
        long min = video.campaign().getMinPaidViews();
        if (views < min) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "У ролика " + VideoFormat.count(views) + " просмотров, а объявление платит за ролики от "
                            + VideoFormat.count(min) + ". Подайте его, когда наберёт");
        }
    }
}
