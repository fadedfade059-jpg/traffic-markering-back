package ru.trafficmarkering.repository.impl;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.AllArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.repository.CampaignDeleter;
import ru.trafficmarkering.repository.CampaignSegmentStats;
import ru.trafficmarkering.repository.CampaignTotals;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.SaverCampaign;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
@AllArgsConstructor
@Log4j2
class CampaignManager implements GetterCampaign, SaverCampaign, CampaignDeleter {

    private final CampaignRepo campaignRepo;
    private final EntityManager entityManager;

    @Override
    public Optional<Campaign> getById(UUID id) {
        try {
            return campaignRepo.findByIdWithCustomer(id);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public Optional<Campaign> getByIdForUpdate(UUID id) {
        return locked(id, LockModeType.PESSIMISTIC_WRITE);
    }

    @Override
    public Optional<Campaign> getByIdForShare(UUID id) {
        return locked(id, LockModeType.PESSIMISTIC_READ);
    }

    /** refresh под блокировкой: строку перечитываем уже после ожидания — видим то, что закоммитил соперник */
    private Optional<Campaign> locked(UUID id, LockModeType mode) {
        if (id == null) {
            return Optional.empty();
        }
        try {
            Optional<Campaign> campaign = campaignRepo.findByIdWithCustomer(id);
            campaign.ifPresent(found -> entityManager.refresh(found, mode));
            return campaign;
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public Optional<Campaign> getByPublicId(String publicId) {
        if (publicId == null || publicId.isBlank()) {
            return Optional.empty();
        }
        try {
            return campaignRepo.findByPublicIdWithCustomer(publicId.trim());
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public List<Campaign> getByCustomerId(Long customerId) {
        try {
            return campaignRepo.findByCustomerId(customerId);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public List<Campaign> getActive() {
        try {
            return campaignRepo.findByStatusWithinPeriod(CampaignStatus.ACTIVE, Instant.now());
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public boolean existsByPublicId(String publicId) {
        try {
            return campaignRepo.existsByPublicId(publicId);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public List<CampaignTotals> getTotalsByCustomer() {
        try {
            return campaignRepo.totalsByCustomer();
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public Optional<Long> getMedianRatePerThousandKopecks() {
        try {
            return Optional.ofNullable(campaignRepo.medianRatePerThousandKopecks()).map(Math::round);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public Optional<Long> getMedianBudgetKopecks() {
        try {
            return Optional.ofNullable(campaignRepo.medianBudgetKopecks()).map(Math::round);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public CampaignSegmentStats getSegmentStats(String topicCode, String excludedPublicId, long rate, long budget) {
        try {
            CampaignSegmentRow row = campaignRepo.segmentStats(topicCode, excludedPublicId, rate, budget);
            return new CampaignSegmentStats(
                    orZero(row.getCampaigns()),
                    row.getMedianRate() != null ? Math.round(row.getMedianRate()) : null,
                    row.getMedianBudget() != null ? Math.round(row.getMedianBudget()) : null,
                    orZero(row.getLowerRate()),
                    orZero(row.getLowerBudget()));
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    private static long orZero(Long value) {
        return value != null ? value : 0L;
    }

    @Override
    public Campaign save(Campaign campaign) {
        try {
            // saveAndFlush, а не save: сервис тут же собирает DTO из возвращённой сущности,
            // а @CreationTimestamp/@UpdateTimestamp Hibernate проставляет только на flush —
            // без него createdAt/updatedAt уезжают в ответ пустыми или устаревшими
            return campaignRepo.saveAndFlush(campaign);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public Campaign saveHandoff(Campaign campaign, long previousOwnerId, long actorId, int applicationsCount) {
        try {
            Campaign saved = campaignRepo.saveAndFlush(campaign);
            recordHandoff(saved, previousOwnerId, actorId, applicationsCount);
            return saved;
        } catch (Exception e) {
            throw new RuntimeException("Database exception", e);
        }
    }

    private void recordHandoff(Campaign saved, long previousOwnerId, long actorId, int applicationsCount) {
        entityManager.createNativeQuery("""
                insert into campaign_handoff (campaign_id, campaign_version, actor_id, previous_owner_id,
                    recipient_id, budget_kopecks, spent_kopecks, applications_count, status)
                values (:id, :version, :actor, :previous, :recipient, :budget, :spent, :count, :status)
                """)
                .setParameter("id", saved.getId())
                .setParameter("version", saved.getVersion())
                .setParameter("actor", actorId)
                .setParameter("previous", previousOwnerId)
                .setParameter("recipient", saved.getCustomer().getId())
                .setParameter("budget", saved.getBudgetKopecks())
                .setParameter("spent", saved.getSpentKopecks())
                .setParameter("count", applicationsCount)
                .setParameter("status", saved.getStatus().name())
                .executeUpdate();
    }

    @Override
    public void deleteById(UUID id) {
        try {
            campaignRepo.deleteById(id);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }
}
