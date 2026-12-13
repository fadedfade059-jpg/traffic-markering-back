package ru.trafficmarkering.service.application.video;

import ru.trafficmarkering.model.campaign.Campaign;

/** Одно звено цепочки проверок ролика. */
interface VideoRule {

    /** Правило работает, только если условие задано в объявлении; по умолчанию — всегда. */
    default boolean appliesTo(Campaign campaign) {
        return true;
    }

    /** Не прошёл — ResponseStatusException с причиной для креатора. */
    void check(SubmittedVideo video);
}
