package ru.trafficmarkering.service.application.video;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.repository.GetterApplication;

import java.util.Objects;

/** Тот же ролик в другом отклике — 409; в этом же (повторный расчёт по работе) — можно. */
@RequiredArgsConstructor
class NotSubmittedBeforeRule implements VideoRule {

    private final GetterApplication getterApplication;

    @Override
    public void check(SubmittedVideo video) {
        Application current = video.application();
        getterApplication.getActiveByVideoKey(video.videoKey()).ifPresent(existing -> {
            if (current.getId() != null && Objects.equals(existing.getId(), current.getId())) {
                return;
            }
            if (Objects.equals(existing.getCreator().getId(), video.creator().getId())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Этот ролик уже подан по объявлению «" + existing.getCampaign().getTitle() + "»");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Этот ролик уже подан на площадке другим креатором");
        });
    }
}
