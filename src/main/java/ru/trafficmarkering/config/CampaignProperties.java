package ru.trafficmarkering.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "campaign")
@Getter
@Setter
public class CampaignProperties {

    /** Минимальный бюджет для запуска объявления, в долларах */
    private long minBudgetUsd = 100;

    public long minBudgetKopecks() {
        return minBudgetUsd * 100;
    }
}
