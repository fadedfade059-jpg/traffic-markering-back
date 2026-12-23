package ru.trafficmarkering.dto.campaign;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.profile.CustomerProfile;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Schema(description = "Объявление целиком: карточка заказчика и публичная страница")
public record CampaignDTO(
        UUID id,
        @Schema(description = "Короткий номер для публичных ссылок") String publicId,
        String title,
        @Schema(description = "Публичное название организации для этого оффера", maxLength = 100) String organizationName,
        String description,
        @Schema(description = "Публичные правила для креаторов в порядке показа") List<String> creatorRules,
        @Schema(description = "Временная ссылка на фотографию; null — фото не загружено") String photoUrl,
        @Schema(description = "Ключ фотографии в хранилище; отправляется обратно при обновлении") String photoKey,
        @Schema(description = "Тематика; null — не выбрана") String topic,
        @Schema(description = "Человекочитаемая тематика", example = "Технологии и гаджеты") String topicDescription,
        @Schema(description = "Средняя ставка за 1000 просмотров по тематике, в центах; null — неизвестна")
        Long topicAverageRatePerThousandKopecks,
        @Schema(description = "Ставка за 1000 просмотров, в центах; при ставках по тематикам — наибольшая из них") Long ratePerThousandKopecks,
        @Schema(description = "Ставки по тематикам роликов; пусто — одна ставка на все ролики") List<CampaignContentRateDTO> contentRates,
        @Schema(description = "Выделенный бюджет, в центах") Long budgetKopecks,
        @Schema(description = "Уже начислено креаторам, в центах") Long spentKopecks,
        @Schema(description = "Остаток бюджета, в центах") Long remainingKopecks,
        @Schema(description = "Статус: DRAFT, ACTIVE, PAUSED, COMPLETED") String status,
        @Schema(description = "Человекочитаемый статус; пауза без бюджета — «На паузе — ждёт бюджета»", example = "Активно") String statusDescription,
        @Schema(description = "Площадки, с которых принимаются ролики: INSTAGRAM, TIKTOK, YOUTUBE_SHORTS") List<String> platforms,
        @Schema(description = "На какую аудиторию рассчитан оффер: CIS, WORLD; на оплату не влияет") String viewRegion,
        @Schema(description = "Человекочитаемый регион аудитории", example = "СНГ") String viewRegionDescription,
        @Schema(description = "Минимальная длина ролика в секундах; null — без ограничения") Integer minVideoSeconds,
        @Schema(description = "Сколько просмотров должен набрать ролик, чтобы его оплатили; null — оплачиваются все") Long minPaidViews,
        @Schema(description = "Сколько просмотров одного ролика оплачивается максимум; null — без потолка") Long maxPaidViews,
        @Schema(description = "Сколько роликов может подать один креатор; null — без ограничения") Integer maxVideosPerCreator,
        @Schema(description = "С какого момента принимаются отклики, ISO-8601; null — сразу") String startsAt,
        @Schema(description = "До какого момента принимаются отклики, ISO-8601; null — бессрочно") String endsAt,
        @Schema(description = "Принимает ли объявление отклики сейчас с учётом статуса, периода и остатка бюджета") boolean acceptingApplications,
        @Schema(description = "Материалы для креатора в порядке показа") List<CampaignMaterialDTO> materials,
        @Schema(description = "Как платит объявление: CONTINUOUS — за просмотры на момент подачи ролика, SNAPSHOT — «ссылка и промокод»") String paymentModel,
        @Schema(description = "Человекочитаемый способ оплаты") String paymentModelDescription,
        @Schema(description = "Общая рекламная ссылка; на публичной странице скрыта до взятия оффера") String promoUrl,
        @Schema(description = "Общий промокод; на публичной странице скрыт до взятия оффера") String promoCode,
        @Schema(description = "Что даёт промокод зрителю") String promoBenefit,
        @Schema(description = "Надбавка за ссылку в профиле, в центах за 1000 просмотров") Long linkBonusPerThousandKopecks,
        @Schema(description = "Надбавка за промокод в закрепе, в центах за 1000 просмотров") Long promoBonusPerThousandKopecks,
        @Schema(description = "Предлагает ли объявление надбавку за ссылку") boolean offersLink,
        @Schema(description = "Предлагает ли объявление надбавку за промокод") boolean offersPromo,
        @Schema(description = "Сколько дней после подачи держать ссылку и закреп") Integer placementRetentionDays,
        @Schema(description = "Потолок вознаграждения за ролик, в центах; null — без потолка") Long maxRewardPerVideoKopecks,
        Long customerId,
        String customerName,
        @Schema(description = "Компания заказчика; null — профиль не заполнен") String customerCompany,
        @Schema(description = "Всего откликов по объявлению") Integer applicationsCount,
        @Schema(description = "Сумма просмотров по одобренным откликам") Long totalViews,
        String createdAt,
        String updatedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Версия для подтверждения передачи в кабинете") Long version,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Часть лимита, которую нельзя вернуть в кошелёк, в центах") Long transferredBudgetKopecks,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Была передача с историей, даже если лимит равен нулю") Boolean handedOff
) {
    /**
     * Агрегаты (счётчик откликов и сумма просмотров) считает сервис запросом к БД —
     * тянуть коллекцию откликов ради двух чисел незачем. Заказчик и его профиль
     * передаются готовыми: связи в сущности ленивые, а профиль вообще в другой таблице.
     * Instant отдаём строками — иначе Jackson сериализует их в epoch-секунды.
     *
     * @param customerProfile профиль заказчика; null — профиль ещё не заполнен
     */
    public static CampaignDTO from(Campaign campaign,
                                   User customer,
                                   CustomerProfile customerProfile,
                                   String photoUrl,
                                   List<CampaignMaterialDTO> materials,
                                   int applicationsCount,
                                   long totalViews) {
        return new CampaignDTO(
                campaign.getId(),
                campaign.getPublicId(),
                campaign.getTitle(),
                campaign.getOrganizationName(),
                campaign.getDescription(),
                List.copyOf(campaign.getCreatorRules()),
                photoUrl,
                campaign.getPhotoKey(),
                campaign.getTopic() != null ? campaign.getTopic().getCode() : null,
                campaign.getTopic() != null ? campaign.getTopic().getName() : null,
                campaign.getTopic() != null ? campaign.getTopic().getAverageRatePerThousandKopecks() : null,
                campaign.getRatePerThousandKopecks(),
                campaign.getContentRates().stream().map(CampaignContentRateDTO::from).toList(),
                campaign.getBudgetKopecks(),
                campaign.getSpentKopecks(),
                campaign.remainingKopecks(),
                campaign.getStatus() != null ? campaign.getStatus().name() : null,
                statusDescription(campaign),
                campaign.getPlatforms().stream().sorted().map(Platform::name).toList(),
                campaign.viewRegion().name(),
                campaign.viewRegion().getDescription(),
                campaign.getMinVideoSeconds(),
                campaign.getMinPaidViews(),
                campaign.getMaxPaidViews(),
                campaign.getMaxVideosPerCreator(),
                campaign.getStartsAt() != null ? campaign.getStartsAt().toString() : null,
                campaign.getEndsAt() != null ? campaign.getEndsAt().toString() : null,
                campaign.acceptsApplicationsAt(Instant.now()),
                materials,
                campaign.paymentModel().name(),
                campaign.paymentModel().getDescription(),
                campaign.getPromoUrl(),
                campaign.getPromoCode(),
                campaign.getPromoBenefit(),
                campaign.getLinkBonusPerThousandKopecks(),
                campaign.getPromoBonusPerThousandKopecks(),
                campaign.offersLink(),
                campaign.offersPromo(),
                campaign.getPlacementRetentionDays() != null ? campaign.getPlacementRetentionDays()
                        : (campaign.paysBySnapshot() ? campaign.retentionDays() : null),
                campaign.getMaxRewardPerVideoKopecks(),
                customer != null ? customer.getId() : null,
                customer != null ? customer.getName() : null,
                customerProfile != null ? customerProfile.getCompany() : null,
                applicationsCount,
                totalViews,
                campaign.getCreatedAt() != null ? campaign.getCreatedAt().toString() : null,
                campaign.getUpdatedAt() != null ? campaign.getUpdatedAt().toString() : null,
                campaign.getVersion(), campaign.getTransferredBudgetKopecks(), campaign.isHandedOff());
    }

    /** Для публичной страницы: ссылку и промокод креатор получает, когда берёт оффер в работу. */
    public CampaignDTO withoutPromoMaterials() {
        return new CampaignDTO(id, publicId, title, organizationName, description, creatorRules, photoUrl, photoKey, topic, topicDescription,
                topicAverageRatePerThousandKopecks, ratePerThousandKopecks, contentRates, budgetKopecks, spentKopecks,
                remainingKopecks, status, statusDescription, platforms, viewRegion,
                viewRegionDescription, minVideoSeconds, minPaidViews, maxPaidViews, maxVideosPerCreator, startsAt, endsAt,
                acceptingApplications, materials, paymentModel, paymentModelDescription, null, null, promoBenefit,
                linkBonusPerThousandKopecks, promoBonusPerThousandKopecks, offersLink, offersPromo,
                placementRetentionDays, maxRewardPerVideoKopecks, customerId, customerName, customerCompany,
                applicationsCount, totalViews, createdAt, updatedAt, null, null, null);
    }

    /**
     * Карточка для гостя без входа: что за оффер, сколько платят, условия, обложка и остаток бюджета.
     * Не уходят: ФИО и id заказчика, общий бюджет и потраченное, отклики и просмотры, ключи хранилища,
     * ссылки на файлы материалов (только их названия) и рекламные ссылка с промокодом.
     */
    public CampaignDTO forGuest() {
        List<CampaignMaterialDTO> guestMaterials = materials == null ? List.of()
                : materials.stream().map(CampaignMaterialDTO::withoutAccess).toList();
        return new CampaignDTO(id, publicId, title, organizationName, description, creatorRules, photoUrl, null, topic, topicDescription,
                topicAverageRatePerThousandKopecks, ratePerThousandKopecks, contentRates, null, null,
                remainingKopecks, status, statusDescription, platforms, viewRegion,
                viewRegionDescription, minVideoSeconds, minPaidViews, maxPaidViews, maxVideosPerCreator, startsAt, endsAt,
                acceptingApplications, guestMaterials, paymentModel, paymentModelDescription, null, null, promoBenefit,
                linkBonusPerThousandKopecks, promoBonusPerThousandKopecks, offersLink, offersPromo,
                placementRetentionDays, maxRewardPerVideoKopecks, null, null, customerCompany,
                null, null, createdAt, updatedAt, null, null, null);
    }

    /** Короткая форма: заказчик берётся из самого объявления (нужна открытая транзакция). */
    public static CampaignDTO from(Campaign campaign,
                                   CustomerProfile customerProfile,
                                   String photoUrl,
                                   List<CampaignMaterialDTO> materials,
                                   int applicationsCount,
                                   long totalViews) {
        return from(campaign, campaign.getCustomer(), customerProfile, photoUrl, materials, applicationsCount, totalViews);
    }

    /** Пауза без бюджета — не решение заказчика, а ожидание денег: так и пишем, чтобы было понятно, что делать. */
    public static String statusDescription(Campaign campaign) {
        if (campaign.getStatus() == null) {
            return null;
        }
        boolean noBudget = campaign.getBudgetKopecks() == null || campaign.getBudgetKopecks() == 0;
        if (campaign.budgetExhausted() && campaign.startedBy(Instant.now()) && !campaign.endedBy(Instant.now())) {
            return "Бюджет исчерпан";
        }
        return campaign.getStatus() == CampaignStatus.PAUSED && noBudget
                ? "На паузе — ждёт бюджета"
                : campaign.getStatus().getDescription();
    }

    @com.fasterxml.jackson.annotation.JsonProperty("budgetExhausted")
    public boolean budgetExhausted() {
        return CampaignStatus.ACTIVE.name().equals(status) && remainingKopecks != null && remainingKopecks <= 0;
    }
}
