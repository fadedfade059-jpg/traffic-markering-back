package ru.trafficmarkering.service.application.video;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;

import java.util.stream.Collectors;

/** Площадку определяем по ссылке; ролик должен быть с площадки, которую принимает объявление. */
class AcceptedPlatformRule implements VideoRule {

    @Override
    public void check(SubmittedVideo video) {
        Campaign campaign = video.campaign();
        Platform platform = video.platform();
        if (campaign.acceptsPlatform(platform)) {
            return;
        }
        String accepted = campaign.getPlatforms().stream()
                .sorted()
                .map(Platform::getDescription)
                .collect(Collectors.joining(", "));
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Объявление не принимает ролики с " + platform.getDescription()
                        + (accepted.isEmpty() ? "" : ": подходят только " + accepted));
    }
}
