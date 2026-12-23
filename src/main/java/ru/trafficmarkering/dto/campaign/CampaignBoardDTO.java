package ru.trafficmarkering.dto.campaign;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.profile.CustomerProfile;

import java.util.List;
import java.util.UUID;

@Schema(description = "Карточка объявления на публичной доске")
public record CampaignBoardDTO(
        UUID id,
        @Schema(description = "Короткий номер для публичных ссылок") String publicId,
        String title,
        @Schema(description = "Публичное название организации для этого оффера", maxLength = 100) String organizationName,
        @Schema(description = "Временная ссылка на фотографию; null — фото не загружено") String photoUrl,
        @Schema(description = "Ставка за 1000 просмотров, в центах; при ставках по тематикам — наибольшая из них") Long ratePerThousandKopecks,
        @Schema(description = "Ставки по тематикам роликов; пусто — одна ставка на все ролики") List<CampaignContentRateDTO> contentRates,
        @Schema(description = "Выделенный бюджет, в центах") Long budgetKopecks,
        @Schema(description = "Уже начислено креаторам, в центах") Long spentKopecks,
        @Schema(description = "Остаток бюджета, в центах") Long remainingKopecks,
        @Schema(description = "Площадки, с которых принимаются ролики: INSTAGRAM, TIKTOK, YOUTUBE_SHORTS") List<String> platforms,
        @Schema(description = "На какую аудиторию рассчитан оффер: CIS, WORLD; на оплату не влияет") String viewRegion,
        @Schema(description = "Человекочитаемый регион аудитории", example = "СНГ") String viewRegionDescription,
        @Schema(description = "Минимальная длина ролика в секундах; null — без ограничения") Integer minVideoSeconds,
        @Schema(description = "Сколько просмотров должен набрать ролик, чтобы его оплатили; null — оплачиваются все") Long minPaidViews,
        @Schema(description = "Сколько просмотров одного ролика оплачивается максимум; null — без потолка") Long maxPaidViews,
        @Schema(description = "Сколько роликов может подать один креатор; null — без ограничения") Integer maxVideosPerCreator,
        @Schema(description = "С какого момента принимаются отклики, ISO-8601; null — сразу") String startsAt,
        @Schema(description = "До какого момента принимаются отклики, ISO-8601; null — бессрочно") String endsAt,
        @Schema(description = "Сколько материалов приложил заказчик") int materialsCount,
        @Schema(description = "Как платит объявление: CONTINUOUS или SNAPSHOT («ссылка и промокод»)") String paymentModel,
        @Schema(description = "Надбавка за ссылку в профиле, в центах за 1000 просмотров; 0 — нет") Long linkBonusPerThousandKopecks,
        @Schema(description = "Надбавка за промокод в закрепе, в центах за 1000 просмотров; 0 — нет") Long promoBonusPerThousandKopecks,
        String customerName,
        @Schema(description = "Компания заказчика; null — профиль не заполнен") String customerCompany,
        @Schema(description = "Всего откликов по объявлению") Integer applicationsCount,
        String createdAt
) {
    @com.fasterxml.jackson.annotation.JsonProperty("budgetExhausted")
    public boolean budgetExhausted() {
        return remainingKopecks != null && remainingKopecks <= 0;
    }

    /** Карточка доски для гостя: без ФИО заказчика, общего бюджета с потраченным и числа откликов. */
    public CampaignBoardDTO forGuest() {
        return new CampaignBoardDTO(id, publicId, title, organizationName, photoUrl, ratePerThousandKopecks, contentRates,
                null, null, remainingKopecks, platforms, viewRegion, viewRegionDescription,
                minVideoSeconds, minPaidViews, maxPaidViews, maxVideosPerCreator, startsAt, endsAt, materialsCount, paymentModel,
                linkBonusPerThousandKopecks, promoBonusPerThousandKopecks, null, customerCompany, null, createdAt);
    }

    /**
     * Счётчик откликов сервис считает запросом к БД, заказчик и его профиль передаются
     * готовыми: связь объявления с пользователем ленивая, профиль лежит в другой таблице.
     *
     * @param customerProfile профиль заказчика; null — профиль ещё не заполнен
     */
    public static CampaignBoardDTO from(Campaign campaign,
                                        User customer,
                                        CustomerProfile customerProfile,
                                        String photoUrl,
                                        int applicationsCount) {
        return new CampaignBoardDTO(
                campaign.getId(),
                campaign.getPublicId(),
                campaign.getTitle(),
                campaign.getOrganizationName(),
                photoUrl,
                campaign.getRatePerThousandKopecks(),
                campaign.getContentRates().stream().map(CampaignContentRateDTO::from).toList(),
                campaign.getBudgetKopecks(),
                campaign.getSpentKopecks(),
                campaign.remainingKopecks(),
                campaign.getPlatforms().stream().sorted().map(Platform::name).toList(),
                campaign.viewRegion().name(),
                campaign.viewRegion().getDescription(),
                campaign.getMinVideoSeconds(),
                campaign.getMinPaidViews(),
                campaign.getMaxPaidViews(),
                campaign.getMaxVideosPerCreator(),
                campaign.getStartsAt() != null ? campaign.getStartsAt().toString() : null,
                campaign.getEndsAt() != null ? campaign.getEndsAt().toString() : null,
                campaign.getMaterials().size(),
                campaign.paymentModel().name(),
                campaign.offersLink() ? campaign.linkBonus() : 0L,
                campaign.offersPromo() ? campaign.promoBonus() : 0L,
                customer != null ? customer.getName() : null,
                customerProfile != null ? customerProfile.getCompany() : null,
                applicationsCount,
                campaign.getCreatedAt() != null ? campaign.getCreatedAt().toString() : null);
    }
}
