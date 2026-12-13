package ru.trafficmarkering.service.application.video;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.repository.GetterSocialAccount;

/** У креатора в профиле привязан аккаунт той площадки, с которой ролик. */
@RequiredArgsConstructor
class ConnectedAccountRule implements VideoRule {

    private final GetterSocialAccount getterSocialAccount;

    @Override
    public void check(SubmittedVideo video) {
        if (getterSocialAccount.getActiveByUserIdAndPlatform(video.creator().getId(), video.platform()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Привяжите аккаунт " + video.platform().getDescription()
                            + " в профиле: ролик должен быть выложен с подключённого аккаунта");
        }
    }
}
