package ru.trafficmarkering.brand;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsException;

import java.util.UUID;
import java.util.function.Supplier;

/** Shared only by brand lookups using the same ScrapeCreators key.
 * Resume explicitly after the operator has checked both limits. Never probe for credits. */
@Component
public class BrandScrapeQuota {
    private final JdbcTemplate db;
    private final TransactionTemplate independent;

    public BrandScrapeQuota(JdbcTemplate db, PlatformTransactionManager manager) {
        this.db = db;
        independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    boolean paused() {
        return !Boolean.FALSE.equals(db.queryForObject(
                "select exists(select from brand_scrape_pause where resolved_at is null)", Boolean.class));
    }

    <T> T lookup(Supplier<T> request) {
        if (paused()) throw new ScrapeCreatorsException(402, "Brand source on hold");
        try {
            return request.get();
        } catch (ScrapeCreatorsException e) {
            // The publication transaction will roll back. Persist only the outage, with no task or user data.
            if (e.status() == 402) independent.executeWithoutResult(tx -> db.update(
                    "insert into brand_scrape_pause(id) values(?) on conflict do nothing", UUID.randomUUID()));
            throw e;
        }
    }
}
