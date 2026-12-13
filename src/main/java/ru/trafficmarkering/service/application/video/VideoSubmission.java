package ru.trafficmarkering.service.application.video;

import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.campaign.Campaign;

/**
 * Ролик на проверку: ссылка, как её прислал креатор, объявление и отклик, к которому он ляжет.
 * У нового отклика id ещё нет.
 */
public record VideoSubmission(Campaign campaign, User creator, Application application, String videoUrl) {
}
