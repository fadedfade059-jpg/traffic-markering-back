package ru.trafficmarkering.service.earnings.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Сводка без персональных данных. Нулевое начисление — повод сверить, а не основание для выдачи. */
@Component
@RequiredArgsConstructor
@Log4j2
class LegacyEarningAudit {
    private final JdbcTemplate jdbc;

    @EventListener(ApplicationReadyEvent.class)
    public void report() {
        log.info("Сверка старых начислений {}", jdbc.queryForMap("""
                SELECT count(*) AS approved,
                       count(*) FILTER (WHERE accrued_kopecks = 0 AND measured > 0) AS zero_with_views,
                       count(*) FILTER (WHERE accrued_kopecks = 0 AND measured > 0
                                         AND measured < terms_min_views) AS zero_below_minimum,
                       count(*) FILTER (WHERE accrued_kopecks > credited_kopecks
                                         AND measured < terms_min_views) AS held_below_minimum
                FROM (SELECT accrued_kopecks, credited_kopecks, terms_min_views,
                             coalesce(billing_views, views) AS measured
                      FROM application
                      WHERE terms_source = 'LEGACY' AND status IN ('APPROVED','COMPLETED')) legacy
                """));
    }
}
