package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.repository.GetterCampaign;

import java.util.UUID;

@Component
@RequiredArgsConstructor
public class BrandBudget {
    private final JdbcTemplate db;
    private final GetterCampaign campaigns;
    private final BrandBilling billing;

    public void lock(Campaign campaign) {
        if (!campaign.isBrandAccounts()) return;
        Long owner = campaign.getCustomer().getId();
        // Перечитываем JPA-объект после ожидания конкурентной выдачи, модерации
        // или передачи. При смене владельца прежняя проверка прав уже недействительна.
        Campaign fresh = campaigns.getByIdForUpdate(campaign.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Оффер не найден"));
        if (!owner.equals(fresh.getCustomer().getId()) || !fresh.isBrandAccounts()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Оффер изменился. Обновите страницу");
        }
    }

    public boolean hasTasks(Campaign campaign) {
        return campaign.isBrandAccounts() && Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from brand_task where campaign_id=?)", Boolean.class, campaign.getId()));
    }

    public long reserved(UUID campaignId) {
        return billing.reserved(campaignId);
    }
}
