package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.SaverApplication;
import ru.trafficmarkering.repository.SaverViewSnapshot;
import ru.trafficmarkering.service.fraud.CreatorTrustService;
import ru.trafficmarkering.service.fraud.FraudCheckService;
import ru.trafficmarkering.service.notify.ApplicationNotifications;
import ru.trafficmarkering.service.scrape.ScrapeVideo;
import ru.trafficmarkering.util.PublicIdGenerator;
import ru.trafficmarkering.util.VideoUrls;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Денежный резерв принадлежит выдаче, а не площадке. Начисление и зачисление
 * в кошелёк выполняют только штатные сервисы откликов и заработка. */
@Service
@RequiredArgsConstructor
public class BrandBilling {
    private static final String ACTIVE_TASKS = "('RESERVED','PUBLISHED','REVIEW','SUBMITTED','INSPECTION')";

    private final JdbcTemplate jdbc;
    private final GetterApplication applications;
    private final SaverApplication saver;
    private final SaverViewSnapshot snapshots;
    private final CreatorTrustService trust;
    private final FraudProperties fraudProperties;
    private final FraudCheckService fraud;
    private final ApplicationNotifications notifications;

    private record Reserve(long tasks, long bonus) {
        long total() { return Math.addExact(tasks, bonus); }
    }

    /** Истечение последней брони может произойти параллельно выдаче. Одним запросом
     * считаем все открытые выдачи и по одному бонусу их авторам, включая автора
     * новой выдачи. После закрытия деньги освобождаются, условия и прогресс остаются. */
    private Reserve reserve(UUID campaignId, Long addingCreator) {
        return jdbc.queryForObject("""
                WITH active AS (
                    SELECT creator_id, sum(cap) amount FROM brand_task
                    WHERE campaign_id=? AND status IN %s GROUP BY creator_id
                )
                SELECT coalesce((SELECT sum(amount) FROM active),0),
                    coalesce((SELECT sum(s.bonus) FROM brand_series s
                        WHERE s.campaign_id=? AND s.awarded_id IS NULL AND s.bonus>0
                          AND (s.creator_id=? OR s.creator_id IN (SELECT creator_id FROM active))),0)
                """.formatted(ACTIVE_TASKS), (rs, i) -> new Reserve(rs.getLong(1), rs.getLong(2)),
                campaignId, campaignId, addingCreator);
    }

    public long reserved(UUID campaignId) {
        return reserve(campaignId, null).total();
    }

    public long bonusReserve(UUID campaignId) {
        return reserve(campaignId, null).bonus();
    }

    /** Вызывается под блокировкой кампании в той же транзакции, что INSERT выдачи. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireBudget(Campaign campaign, Long creatorId, long cap, int bonusAfter, long bonus) {
        if (!campaign.isBrandAccounts() || cap <= 0 || bonus < 0 || bonusAfter < 0 || bonus > 0 && bonusAfter == 0) {
            throw new IllegalArgumentException("Проверьте лимит выплаты и условия бонуса");
        }
        if (Objects.equals(campaign.getCustomer().getId(), creatorId)) {
            throw new IllegalArgumentException("Нельзя брать ролики собственного оффера");
        }
        requireTrust(creatorId);
        UUID campaignId = campaign.getId();
        jdbc.update("""
                INSERT INTO brand_series(campaign_id,creator_id,goal,bonus) VALUES (?,?,?,?)
                ON CONFLICT (campaign_id,creator_id) DO NOTHING
                """, campaignId, creatorId, bonusAfter, bonus);
        if (campaign.remainingKopecks() - reserve(campaignId, creatorId).total() < cap) {
            throw new IllegalArgumentException("Не хватает бюджета на новую выдачу и бонус. Уже взятые ролики можно подать.");
        }
    }

    private TrustLevel requireTrust(Long creatorId) {
        TrustLevel level = trust.levelOf(creatorId);
        if (level.blocksApplications()) {
            throw new IllegalArgumentException("Приём работ ограничен антифродом");
        }
        return level;
    }

    public long payableViews(Long creatorId, long views) {
        if (views < 0) throw new IllegalArgumentException("Недопустимое число просмотров");
        return requireTrust(creatorId).capsPayableViews()
                ? Math.min(views, fraudProperties.getNewCreatorMaxPayableViews()) : views;
    }

    private record Terms(long rate, long cap, int delay, Long min, Long max, Instant published) {}

    /** Время и счётчик передаёт сервер. Ручной разбор также уходит на модерацию. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Application submit(Campaign campaign, User creator, UUID taskId, String url, Platform platform,
                              Instant publishedAt, long views, Instant capturedAt, ScrapeVideo scrape) {
        if (!campaign.isBrandAccounts() || creator.getId().equals(campaign.getCustomer().getId())
                || platform == null || platform != VideoUrls.detectPlatform(url)
                || publishedAt == null || capturedAt == null
                || (scrape != null && !Objects.equals(scrape.views(), views))) {
            throw new IllegalArgumentException("Не удалось подтвердить публикацию и замер");
        }
        String key = VideoUrls.videoKey(platform, url);
        Terms terms = jdbc.query("""
                SELECT t.rate,t.cap,t.delay,t.min_views,t.max_views,p.published_at
                FROM brand_task t JOIN brand_post p ON p.task_id=t.id
                WHERE t.id=? AND t.campaign_id=? AND t.creator_id=? AND t.application_id IS NULL
                  AND t.status IN ('PUBLISHED','REVIEW') AND p.platform=? AND p.video_key=?
                  AND (t.selected_platform IS NULL OR t.selected_platform=p.platform)
                FOR UPDATE OF t
                """, (rs, i) -> new Terms(rs.getLong(1), rs.getLong(2), rs.getInt(3),
                        rs.getObject(4, Long.class), rs.getObject(5, Long.class), rs.getTimestamp(6).toInstant()),
                taskId, campaign.getId(), creator.getId(), platform.name(), key).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Публикация не подтверждена или уже подана"));
        if (!terms.published().equals(publishedAt)
                || capturedAt.isBefore(publishedAt.plus(Duration.ofHours(terms.delay())))
                || !capturedAt.isBefore(publishedAt.plus(Duration.ofDays(7)))) {
            throw new IllegalArgumentException("Зафиксировать просмотры в это время нельзя");
        }
        long payable = payableViews(creator.getId(), views);
        if (terms.min() != null && payable < terms.min()) {
            throw new IllegalArgumentException("Для подачи нужно не менее " + terms.min() + " оплачиваемых просмотров");
        }
        if (applications.getActiveByVideoKey(key).isPresent()) {
            throw new IllegalArgumentException("Этот ролик уже подан на оплату");
        }
        Application work = saver.save(Application.builder()
                .publicId(PublicIdGenerator.generateUnique(applications::existsByPublicId))
                .creator(creator).campaign(campaign).brandTaskId(taskId).status(ApplicationStatus.PENDING)
                .platform(platform).videoUrl(url).videoKey(key).videoPublishedAt(publishedAt)
                .views(views).viewsSyncedAt(capturedAt).billingViews(payable).submittedAt(capturedAt)
                .termsSource("SUBMISSION").baseRateKopecks(terms.rate()).termsMaxRewardKopecks(terms.cap())
                .termsMinViews(terms.min()).termsMaxViews(terms.max())
                .comment(scrape == null ? "Бренд-аккаунты · ручной замер, проверьте доказательства"
                        : "Бренд-аккаунты · просмотры зафиксированы")
                .build());
        var snapshot = ApplicationViewSnapshot.builder().application(work).capturedAt(capturedAt).views(views)
                .source(scrape == null ? ViewSource.MANUAL : ViewSource.SCRAPE_CREATORS);
        if (scrape != null) {
            snapshot.likes(scrape.likes()).comments(scrape.comments()).shares(scrape.shares()).saves(scrape.saves());
        }
        work.setBillingSnapshot(snapshots.save(snapshot.build()));
        fraud.check(work);
        saver.save(work);
        notifications.submitted(work);
        return work;
    }

    /** Одна операция с решением модератора, списанием резерва и пересчётом бюджета. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void decide(Application work, ApplicationStatus status) {
        if (work.getStatus() != ApplicationStatus.PENDING ||
                status != ApplicationStatus.APPROVED && status != ApplicationStatus.REJECTED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "По этой выдаче уже принято решение");
        }
        boolean approved = status == ApplicationStatus.APPROVED;
        if (approved && work.fraudStatus().blocksAccrual()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала проверьте решение антифрода");
        }
        int changed = jdbc.update("""
                UPDATE brand_task SET status=? WHERE id=? AND application_id=? AND status='SUBMITTED'
                """, status.name(), work.getBrandTaskId(), work.getId());
        if (changed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Обновите карточку выдачи");
        }
        if (!approved) return;
        List<Long> bonus = jdbc.queryForList("""
                UPDATE brand_series s SET awarded_id=?
                WHERE s.campaign_id=? AND s.creator_id=? AND s.awarded_id IS NULL AND s.bonus>0
                  AND s.goal <= (SELECT count(DISTINCT t.video_id) FROM brand_task t
                    WHERE t.campaign_id=s.campaign_id AND t.creator_id=s.creator_id AND t.status='APPROVED')
                RETURNING s.bonus
                """, Long.class, work.getId(), work.getCampaign().getId(), work.getCreator().getId());
        if (!bonus.isEmpty()) work.setBrandBonusKopecks(bonus.get(0));
    }
}
