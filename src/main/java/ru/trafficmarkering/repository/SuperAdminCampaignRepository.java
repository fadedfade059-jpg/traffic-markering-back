package ru.trafficmarkering.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.dto.admin.SuperAdminCampaignDTO;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignStatus;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class SuperAdminCampaignRepository {
    private final JdbcTemplate jdbc;

    /** Один запрос без обложек, материалов, профилей заказчиков и загрузки откликов. */
    public List<SuperAdminCampaignDTO> list() {
        return jdbc.query("""
                select c.id, c.public_id, c.title, c.organization_name, u.name as customer_name,
                       c.status, c.budget_kopecks, c.spent_kopecks, c.starts_at, c.ends_at
                  from campaign c join users u on u.id = c.customer_id
                 order by c.created_at desc, c.id
                """, (row, index) -> SuperAdminCampaignDTO.from(Campaign.builder()
                .id(row.getObject("id", UUID.class))
                .publicId(row.getString("public_id"))
                .title(row.getString("title"))
                .organizationName(row.getString("organization_name"))
                .status(CampaignStatus.valueOf(row.getString("status")))
                .budgetKopecks(row.getObject("budget_kopecks", Long.class))
                .spentKopecks(row.getObject("spent_kopecks", Long.class))
                .startsAt(instant(row.getTimestamp("starts_at")))
                .endsAt(instant(row.getTimestamp("ends_at")))
                .build(), row.getString("customer_name")));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
