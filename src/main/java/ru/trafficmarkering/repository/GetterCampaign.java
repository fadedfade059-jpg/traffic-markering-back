package ru.trafficmarkering.repository;

import ru.trafficmarkering.model.campaign.Campaign;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;

public interface GetterCampaign {

    Optional<Campaign> getById(UUID id);

    /** Имена только запрошенных папок материалов внутри объявления. */
    Map<UUID, String> materialFolders(UUID campaignId, Set<UUID> characterIds, boolean includeHidden);

    /**
     * Объявление под эксклюзивной блокировкой строки (SELECT … FOR UPDATE) до конца транзакции: ждёт, пока
     * закончатся идущие отклики (они держат FOR SHARE), и не пускает новые. Берёт передача объявления
     */
    Optional<Campaign> getByIdForUpdate(UUID id);

    /**
     * Объявление под разделяемой блокировкой строки (SELECT … FOR SHARE) до конца транзакции: отклики не мешают
     * друг другу, но не идут параллельно с передачей объявления (FOR UPDATE). Берёт создание отклика
     */
    Optional<Campaign> getByIdForShare(UUID id);

    /** Ищет объявление по короткому публичному номеру — по нему ходит фронт и внешние ссылки. */
    Optional<Campaign> getByPublicId(String publicId);

    /** Объявления заказчика, новые сверху. */
    List<Campaign> getByCustomerId(Long customerId);

    /** Объявления для публичной доски: только ACTIVE и в пределах периода действия, новые сверху. */
    List<Campaign> getActive();

    /** Нужна генератору публичных номеров, чтобы не выдать занятый. */
    boolean existsByPublicId(String publicId);

    List<CampaignTotals> getTotalsByCustomer();

    Optional<Long> getMedianRatePerThousandKopecks();

    Optional<Long> getMedianBudgetKopecks();

    /**
     * Запущенные объявления тематики, кроме самого объявления excludedPublicId.
     * rate и budget — значения сравниваемого объявления: по ним считается, у скольких ниже.
     */
    CampaignSegmentStats getSegmentStats(String topicCode, String excludedPublicId, long rate, long budget);
}
