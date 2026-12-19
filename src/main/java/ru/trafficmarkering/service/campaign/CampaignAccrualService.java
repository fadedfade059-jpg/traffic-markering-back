package ru.trafficmarkering.service.campaign;

import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.campaign.Campaign;

import java.util.UUID;

public interface CampaignAccrualService {

    /** Сколько начислили бы при одобрении сейчас, в центах. Не резервирует бюджет. */
    long previewApproval(Application application);

    /**
     * Пересчитывает начисления по всему объявлению целиком и записывает spentKopecks.
     * Считаем не «дельту», а всё заново и в фиксированном порядке (created_at, id).
     * Уже зачисленное в кошельки не раздаём заново, даже если изменились просмотры или статус.
     * Результат не зависит от того, сколько раз и в каком порядке приходили правки
     * просмотров, а сумма начислений всегда сходится с потраченным бюджетом.
     * Зовётся при любом изменении просмотров, статуса отклика, ставки или бюджета.
     */
    void recalculate(Campaign campaign);

    void recalculate(UUID campaignId);

    /** Проверяет остаток перед зачислением, если прежний расчёт не учёл необратимые выплаты. */
    void reconcilePriorCredits();
}
