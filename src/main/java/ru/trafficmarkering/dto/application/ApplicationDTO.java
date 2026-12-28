package ru.trafficmarkering.dto.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.dto.fraud.FraudFlagDTO;
import ru.trafficmarkering.dto.placement.ApplicationPlacementDTO;
import ru.trafficmarkering.model.fraud.TrustLevel;

import java.util.List;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.profile.CreatorProfile;

import java.util.UUID;

@Schema(description = "Отклик креатора: и в списке заказчика, и в списке креатора")
public record ApplicationDTO(
        UUID id,
        @Schema(description = "Короткий номер отклика") String publicId,
        UUID campaignId,
        @Schema(description = "Короткий номер объявления для ссылки на него") String campaignPublicId,
        String campaignTitle,
        @Schema(description = "Когда объявление перестаёт принимать отклики и ролики, ISO-8601; null — бессрочно") String campaignEndsAt,
        @Schema(description = "Ставка ролика за 1000 просмотров, в центах: по выбранной тематике или общая ставка объявления") Long ratePerThousandKopecks,
        @Schema(description = "Тематика ролика, выбранная при подаче; null — объявление без ставок по тематикам") String contentTopic,
        Long creatorId,
        String creatorName,
        @Schema(description = "Telegram креатора из профиля; null — не заполнен") String creatorTelegram,
        @Schema(description = "Площадка: TELEGRAM, INSTAGRAM, TIKTOK, YOUTUBE_SHORTS") String platform,
        @Schema(description = "Человекочитаемая площадка", example = "TikTok") String platformDescription,
        String videoUrl,
        @Schema(description = "Временная ссылка на запись экрана со статистикой ролика; null — не приложена") String statsRecordingUrl,
        String comment,
        @Schema(description = "Статус: IN_PROGRESS (взят в работу, ролика ещё нет), PENDING, APPROVED, REJECTED, COMPLETED") String status,
        @Schema(description = "Человекочитаемый статус", example = "Одобрен") String statusDescription,
        @Schema(description = "Набранные просмотры") Long views,
        @Schema(description = "Начислено креатору, в центах") Long accruedKopecks,
        @Schema(description = "Когда просмотры обновлялись в последний раз, ISO-8601") String viewsSyncedAt,
        @Schema(description = "Уже зачислено в кошелёк креатора, в центах") Long creditedKopecks,
        @Schema(description = "Когда ролик опубликован на площадке, ISO-8601; null — неизвестно") String videoPublishedAt,
        @Schema(description = "Вердикт антифрода: CLEAN, SUSPICIOUS, FRAUD, VERIFIED") String fraudStatus,
        @Schema(description = "Человекочитаемый вердикт", example = "Чисто") String fraudStatusDescription,
        @Schema(description = "Баллы скоринга 0–100; креатору не показываются") Integer fraudScore,
        @Schema(description = "Сработавшие правила; креатору не показываются") List<FraudFlagDTO> fraudFlags,
        @Schema(description = "Репутация креатора: NEW, TRUSTED, RESTRICTED, BLOCKED") String creatorTrustLevel,
        @Schema(description = "Человекочитаемая репутация", example = "Новичок") String creatorTrustLevelDescription,
        @Schema(description = "Когда отклик прошёл модерацию, ISO-8601; null — ещё не проверен") String moderatedAt,
        @Schema(description = "Кто решил ролик: менеджер из Telegram-бота («@ivan_moder (Иван)») или пользователь сайта; "
                + "только для админов, креатору и заказчику — null") String moderatedByName,
        @Schema(description = "Причина отказа; есть только у REJECTED") String rejectionReason,
        @Schema(description = "На сколько процентов снижена выплата (1–99), иначе null") Integer payoutReductionPercent,
        @Schema(description = "Причина снижения для креатора") String payoutReductionReason,
        @Schema(description = "Как платит объявление: CONTINUOUS или SNAPSHOT («ссылка и промокод»)") String paymentModel,
        @Schema(description = "Работа «ссылка и промокод»: ставки, снимок, материалы и надбавки; null у обычных откликов")
        ApplicationPlacementDTO placement,
        String createdAt,
        String updatedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Номер выдачи готового ролика бренд-аккаунта") UUID brandTaskId,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Разовый бонус за серию, включённый в начисление, в центах") Long brandBonusKopecks,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Расчёт и оригинал только для очереди модерации бренд-аккаунтов") BrandPreview brandPreview
) {
    public record BrandPreview(long video, long seriesBonus, long total, Long cap, Long minViews, Long maxViews,
                               long billingViews, String submittedAt, String originalUrl,
                               UUID brandTaskId, String platform, String videoKey, String source,
                               Long views, String capturedAt, String publishedAt, boolean proofConfirmed,
                               UUID proofVersion, boolean legacyProofRequired, String proofIssue) {}

    public ApplicationDTO withBrandPreview(BrandPreview value) {
        return new ApplicationDTO(id, publicId, campaignId, campaignPublicId, campaignTitle, campaignEndsAt,
                ratePerThousandKopecks, contentTopic, creatorId, creatorName, creatorTelegram, platform,
                platformDescription, videoUrl, statsRecordingUrl, comment, status, statusDescription, views,
                accruedKopecks, viewsSyncedAt, creditedKopecks, videoPublishedAt, fraudStatus,
                fraudStatusDescription, fraudScore, fraudFlags, creatorTrustLevel, creatorTrustLevelDescription,
                moderatedAt, moderatedByName, rejectionReason, payoutReductionPercent, payoutReductionReason,
                paymentModel, placement, createdAt, updatedAt, brandTaskId, brandBonusKopecks, value);
    }

    /**
     * Объявление и креатора передаём готовыми: обе связи в сущности ленивые, а имя
     * креатора и заголовок объявления нужны в каждом списке. Telegram лежит в профиле —
     * это отдельная таблица, поэтому он тоже приходит извне.
     * Instant отдаём строками — иначе Jackson сериализует их в epoch-секунды.
     *
     * @param creatorProfile профиль креатора; null — профиль ещё не заполнен
     */
    public static ApplicationDTO from(Application application,
                                      Campaign campaign,
                                      User creator,
                                      CreatorProfile creatorProfile) {
        TrustLevel trustLevel = creatorProfile != null ? creatorProfile.trustLevel() : TrustLevel.NEW;
        return new ApplicationDTO(
                application.getId(),
                application.getPublicId(),
                campaign != null ? campaign.getId() : null,
                campaign != null ? campaign.getPublicId() : null,
                campaign != null ? campaign.getTitle() : null,
                campaign != null && campaign.getEndsAt() != null ? campaign.getEndsAt().toString() : null,
                campaign != null || application.getBaseRateKopecks() != null ? application.rateFor(campaign) : null,
                application.getContentTopic(),
                creator != null ? creator.getId() : null,
                creator != null ? creator.getName() : null,
                creatorProfile != null ? creatorProfile.getTelegram() : null,
                application.getPlatform() != null ? application.getPlatform().name() : null,
                application.getPlatform() != null ? application.getPlatform().getDescription() : null,
                application.getVideoUrl(),
                null,
                application.getComment(),
                application.getStatus() != null ? application.getStatus().name() : null,
                application.getStatus() != null ? application.getStatus().getDescription() : null,
                application.getViews(),
                application.getAccruedKopecks(),
                application.getViewsSyncedAt() != null ? application.getViewsSyncedAt().toString() : null,
                application.getCreditedKopecks(),
                application.getVideoPublishedAt() != null ? application.getVideoPublishedAt().toString() : null,
                application.fraudStatus().name(),
                application.fraudStatus().getDescription(),
                application.fraudScoreValue(),
                application.fraudFlags().stream().map(FraudFlagDTO::from).toList(),
                trustLevel.name(),
                trustLevel.getDescription(),
                application.getModeratedAt() != null ? application.getModeratedAt().toString() : null,
                moderatorName(application),
                application.getRejectionReason(),
                application.getPayoutReductionPercent(),
                application.getPayoutReductionReason(),
                campaign != null ? campaign.paymentModel().name() : null,
                null,
                application.getCreatedAt() != null ? application.getCreatedAt().toString() : null,
                application.getUpdatedAt() != null ? application.getUpdatedAt().toString() : null,
                application.getBrandTaskId(), application.getBrandBonusKopecks(), null);
    }

    /** Копия для кабинета креатора: вердикт остаётся, баллы и правила скрываются. */
    public ApplicationDTO forCreator() {
        return new ApplicationDTO(id, publicId, campaignId, campaignPublicId, campaignTitle, campaignEndsAt,
                ratePerThousandKopecks, contentTopic,
                creatorId, creatorName, creatorTelegram, platform,
                platformDescription, videoUrl, statsRecordingUrl, comment, status, statusDescription, views,
                accruedKopecks, viewsSyncedAt, creditedKopecks, videoPublishedAt, fraudStatus,
                fraudStatusDescription, null, List.of(), creatorTrustLevel, creatorTrustLevelDescription,
                moderatedAt, null, rejectionReason, payoutReductionPercent, payoutReductionReason,
                paymentModel, placement, createdAt, updatedAt, brandTaskId, brandBonusKopecks, null);
    }

    /** Копия для заказчика: внутренняя кухня модерации (кто из менеджеров решил) ему не нужна */
    public ApplicationDTO withoutModerator() {
        return new ApplicationDTO(id, publicId, campaignId, campaignPublicId, campaignTitle, campaignEndsAt,
                ratePerThousandKopecks, contentTopic,
                creatorId, creatorName, creatorTelegram, platform,
                platformDescription, videoUrl, statsRecordingUrl, comment, status, statusDescription, views,
                accruedKopecks, viewsSyncedAt, creditedKopecks, videoPublishedAt, fraudStatus,
                fraudStatusDescription, fraudScore, fraudFlags, creatorTrustLevel, creatorTrustLevelDescription,
                moderatedAt, null, rejectionReason, payoutReductionPercent, payoutReductionReason,
                paymentModel, placement, createdAt, updatedAt, brandTaskId, brandBonusKopecks, null);
    }

    private static String moderatorName(Application application) {
        if (application.getModeratedByModerator() != null) {
            return application.getModeratedByModerator().label() + " · бот модерации";
        }
        return application.getModeratedBy() != null ? application.getModeratedBy().getName() : null;
    }

    /** Копия с условиями «ссылка и промокод»: их собирает сервис — для доказательств нужны ссылки хранилища. */
    public ApplicationDTO withPlacement(ApplicationPlacementDTO value) {
        return new ApplicationDTO(id, publicId, campaignId, campaignPublicId, campaignTitle, campaignEndsAt,
                ratePerThousandKopecks, contentTopic,
                creatorId, creatorName, creatorTelegram, platform,
                platformDescription, videoUrl, statsRecordingUrl, comment, status, statusDescription, views,
                accruedKopecks, viewsSyncedAt, creditedKopecks, videoPublishedAt, fraudStatus,
                fraudStatusDescription, fraudScore, fraudFlags, creatorTrustLevel, creatorTrustLevelDescription,
                moderatedAt, moderatedByName, rejectionReason, payoutReductionPercent, payoutReductionReason,
                paymentModel, value, createdAt, updatedAt, brandTaskId, brandBonusKopecks, brandPreview);
    }

    /** Копия со ссылкой на запись статистики: ссылку подписывает хранилище, его знает сервис. */
    public ApplicationDTO withStatsRecording(String url) {
        return new ApplicationDTO(id, publicId, campaignId, campaignPublicId, campaignTitle, campaignEndsAt,
                ratePerThousandKopecks, contentTopic,
                creatorId, creatorName, creatorTelegram, platform,
                platformDescription, videoUrl, url, comment, status, statusDescription, views,
                accruedKopecks, viewsSyncedAt, creditedKopecks, videoPublishedAt, fraudStatus,
                fraudStatusDescription, fraudScore, fraudFlags, creatorTrustLevel, creatorTrustLevelDescription,
                moderatedAt, moderatedByName, rejectionReason, payoutReductionPercent, payoutReductionReason,
                paymentModel, placement, createdAt, updatedAt, brandTaskId, brandBonusKopecks, brandPreview);
    }

    /** Короткая форма: объявление и креатор берутся из отклика (нужна открытая транзакция). */
    public static ApplicationDTO from(Application application, CreatorProfile creatorProfile) {
        return from(application, application.getCampaign(), application.getCreator(), creatorProfile);
    }
}
