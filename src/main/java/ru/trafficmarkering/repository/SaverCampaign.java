package ru.trafficmarkering.repository;

import ru.trafficmarkering.model.campaign.Campaign;

public interface SaverCampaign {
    Campaign save(Campaign campaign);

    /** Сохранить смену владельца и записать её основание в этой же транзакции. */
    Campaign saveHandoff(Campaign campaign, long previousOwnerId, long actorId, int applicationsCount);
}
