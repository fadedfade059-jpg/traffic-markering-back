package ru.trafficmarkering.service.application.impl;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.campaign.Campaign;

/** Только входящие работы. Модерация и уточнение доказательств уже поданных работ продолжаются. */
final class SubmissionBudget {
    private SubmissionBudget() {}

    static void requireAvailable(Campaign campaign) {
        if (campaign.budgetExhausted()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Бюджет исчерпан. Приём заявок возобновится после пополнения.");
        }
    }
}
