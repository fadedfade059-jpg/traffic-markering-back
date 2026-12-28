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
import ru.trafficmarkering.util.PayoutCalculator;
import ru.trafficmarkering.util.PublicIdGenerator;
import ru.trafficmarkering.util.VideoUrls;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    // Keep the anti-fraud decision stable until the task transaction completes.
    String eligibilityHold(Long uid,long views,Long minimum) {
        var level=jdbc.queryForList("select coalesce(trust_level,'NEW') from creator_profile where user_id=? for update",
                String.class,uid).stream().findFirst().map(TrustLevel::valueOf).orElse(TrustLevel.NEW);
        if (level.blocksApplications()) return "BLOCKED";
        long allowed=level.capsPayableViews() ? Math.min(views,fraudProperties.getNewCreatorMaxPayableViews()) : views;
        return minimum!=null && allowed<minimum ? "BELOW_MIN" : null;
    }

    public record ModerationItem(long bonus, String originalKey, boolean proofConfirmed,
                                 String effectiveProofKey, UUID proofVersion, boolean legacyProofRequired, String proofIssue) {}


    private static final String PROOF_MATCH = """
            SELECT 1 FROM brand_proof_check pc
            JOIN application a ON a.id=pc.application_id
            JOIN brand_current_proof bp ON bp.application_id=a.id AND bp.snapshot_id=pc.snapshot_id
              AND bp.recording_key=pc.recording_key AND NOT bp.needs_replacement
            JOIN application_view_snapshot m ON m.id=pc.snapshot_id AND m.id=a.billing_snapshot_id
            WHERE m.views=pc.observed_views AND date_trunc('second',m.captured_at)=date_trunc('second',pc.observed_at)
            """;

    private static final String PENDING_PREVIEW = """
            SELECT pending.application_id, v.delivery_key as file_key, pending.proof_issue,
                bp.recording_key, bp.needs_replacement, r.proof_version,
            """ + " EXISTS (" + PROOF_MATCH + " AND a.id=pending.application_id) AS proof_confirmed, " + """
                CASE WHEN s.awarded_id IS NULL AND s.bonus>0
                    AND s.goal <= (SELECT count(DISTINCT t.video_id) FROM brand_task t
                      WHERE t.campaign_id=pending.campaign_id AND t.creator_id=pending.creator_id
                        AND (t.status='APPROVED' OR t.id=pending.id))
                  THEN s.bonus ELSE 0 END AS bonus
            FROM brand_task pending JOIN brand_delivery v
                ON v.id=pending.video_id AND v.campaign_id=pending.campaign_id
            LEFT JOIN brand_series s ON pending.campaign_id=s.campaign_id AND pending.creator_id=s.creator_id
            LEFT JOIN brand_current_proof bp ON bp.application_id=pending.application_id AND bp.task_id=pending.id
            LEFT JOIN brand_recording r ON r.frozen_key=bp.recording_key
            WHERE pending.status='SUBMITTED' AND pending.application_id IS NOT NULL
            """;

    /** Перечитываем очередь одним запросом, не загружаем все работы кампании для каждой строки. */
    public Map<UUID, ModerationItem> moderationItems() {
        return moderationItems(PENDING_PREVIEW);
    }

    public ModerationItem moderationItem(UUID applicationId) {
        return moderationItems(PENDING_PREVIEW+" AND pending.application_id=?",applicationId).get(applicationId);
    }

    public String authorProofKey(UUID applicationId,Long uid) {
        return jdbc.queryForList("""
                select bp.recording_key from brand_current_proof bp join brand_task t on t.id=bp.task_id
                where bp.application_id=? and t.creator_id=? and bp.recording_key is not null
                """,String.class,applicationId,uid).stream().findFirst().orElse(null);
    }

    private Map<UUID,ModerationItem> moderationItems(String query,Object... args) {
        return jdbc.query(query, rs -> {
            Map<UUID, ModerationItem> rows = new HashMap<>();
            while (rs.next()) rows.put(rs.getObject("application_id", UUID.class),
                    new ModerationItem(rs.getLong("bonus"), rs.getString("file_key"), rs.getBoolean("proof_confirmed"),
                            rs.getString("recording_key"),rs.getObject("proof_version",UUID.class),
                            rs.getBoolean("needs_replacement"),rs.getString("proof_issue")));
            return rows;
        },args);
    }

    /** Только предварительный расчёт. Деньги серии уже входят в резерв, решение здесь не записываем. */
    public long previewSeriesBonus(Application candidate) {
        if (!candidate.isBrandSubmission() || candidate.getStatus() != ApplicationStatus.PENDING
                || candidate.fraudStatus().blocksAccrual()) return 0L;
        return jdbc.query(PENDING_PREVIEW + " AND pending.id=? AND pending.application_id=?",
                (rs, i) -> rs.getLong("bonus"), candidate.getBrandTaskId(), candidate.getId())
                .stream().findFirst().orElse(0L);
    }

    /** Сумма за ролик по зафиксированному замеру с учётом всех ограничений выдачи. */
    public static long videoReward(Application work) {
        Campaign campaign = work.getCampaign();
        long views = work.billingViewsValue();
        if (!work.qualifies(campaign, views)) return 0L;
        long base = PayoutCalculator.accrual(work.cappedViews(campaign, views),
                work.reservedRate(), work.maximumReward(campaign));
        return PayoutCalculator.afterReduction(base, work.getPayoutReductionPercent());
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
                  AND t.status IN ('PUBLISHED','REVIEW') AND p.platform=? AND p.video_key=? AND p.verified
                  AND (t.status<>'REVIEW' OR (t.captured_at=? AND t.selected_platform=p.platform))
                  AND (t.selected_platform IS NULL OR t.selected_platform=p.platform)
                FOR UPDATE OF t
                """, (rs, i) -> new Terms(rs.getLong(1), rs.getLong(2), rs.getInt(3),
                        rs.getObject(4, Long.class), rs.getObject(5, Long.class), rs.getTimestamp(6).toInstant()),
                taskId, campaign.getId(), creator.getId(), platform.name(), key, Timestamp.from(capturedAt)).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Публикация не подтверждена или уже подана"));
        if (!terms.published().equals(publishedAt)
                || capturedAt.isBefore(publishedAt.plus(Duration.ofHours(terms.delay())))
                || !capturedAt.isBefore(publishedAt.plus(Duration.ofDays(7)))) {
            throw new IllegalArgumentException("Зафиксировать просмотры в это время нельзя");
        }
        BrandOwnership.require(jdbc,campaign.getId(),creator.getId(),taskId,platform);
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
    public void decide(Application work, ApplicationStatus status, User reviewer) {
        Long creatorId = work.getCreator().getId();
        if (reviewer != null) {
            if (!reviewer.getRole().isAdmin() || creatorId.equals(reviewer.getId())
                    || work.getCampaign().getCustomer().getId().equals(reviewer.getId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Эту работу должен проверить другой модератор");
            }
        } else {
            var manager = work.getModeratedByModerator();
            if (manager == null || !manager.isEnabled() || !manager.hasPrivateChat()
                    || Boolean.TRUE.equals(jdbc.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM studio_profile WHERE user_id IN (?,?) AND telegram_id=?)
                            """, Boolean.class, creatorId, work.getCampaign().getCustomer().getId(), manager.getTelegramId()))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Эту работу должен проверить другой менеджер");
            }
        }
        if (work.getStatus() != ApplicationStatus.PENDING ||
                status != ApplicationStatus.APPROVED && status != ApplicationStatus.REJECTED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "По этой выдаче уже принято решение");
        }
        boolean approved = status == ApplicationStatus.APPROVED;
        if (approved && !Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select from brand_task t join brand_delivery v on v.id=t.video_id
                   where t.id=? and v.delivery_key is not null)
                """,Boolean.class,work.getBrandTaskId()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала владелец должен подтвердить исходный файл");
        }
        // Serialize proof invalidation / replacement and approval on the same task.
        if (approved) jdbc.queryForObject("select id from brand_task where id=? for update",UUID.class,work.getBrandTaskId());
        if (approved && !BrandOwnership.connected(jdbc,work.getCampaign().getId(),creatorId,work.getBrandTaskId(),work.getPlatform())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала восстановите связь с исходным аккаунтом креатора");
        }
        if (approved && (work.getStatsRecordingKey()!=null || work.getBillingSnapshot()==null
                || work.getBillingSnapshot().getSource()==ViewSource.MANUAL)
                && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (" + PROOF_MATCH + " AND a.id=?)",
                Boolean.class,work.getId()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала сверьте запись и время исходного замера в кабинете");
        }
        if (approved && work.fraudStatus().blocksAccrual()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала проверьте решение антифрода");
        }
        int changed = jdbc.update("""
                UPDATE brand_task SET status=? WHERE id=? AND application_id=? AND status='SUBMITTED'
                  AND campaign_id=? AND creator_id=?
                """, status.name(), work.getBrandTaskId(), work.getId(), work.getCampaign().getId(), creatorId);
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
