package ru.trafficmarkering.service.campaign;

import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.campaign.Campaign;

import java.util.UUID;

public interface CampaignAccrualService {

    /** Сколько начислили бы при одобрении сейчас, в центах. Не резервирует бюджет. */
    long previewApproval(Application application);

    record Approval(long video, long seriesBonus) {
        public long total() { return Math.addExact(video, seriesBonus); }
    }

    /** Снижение модератором относится только к ролику, разовый бонус серии не меняется. */
    Approval previewBreakdown(Application application);

    /**
     * Пересчитывает начисления по всему объявлению целиком и записывает spentKopecks.
     * Считаем не «дельту», а всё заново и в фиксированном порядке (created_at, id).
     * Зачисления и одобренные резервы защищены. В порядке очереди распределяется
     * только свободная часть бюджета. Повторный запуск не уменьшает резерв.
     * Зовётся при любом изменении просмотров, статуса отклика, ставки или бюджета.
     */
    void recalculate(Campaign campaign);

    void recalculate(UUID campaignId);

    /** Проверяет остаток перед зачислением, если прежний расчёт не учёл необратимые выплаты. */
    void reconcilePriorCredits();
}
