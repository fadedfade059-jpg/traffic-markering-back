package ru.trafficmarkering.service.moderation;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Непустая V74 в отдельной временной PostgreSQL. Только вымышленные строки, без запуска приложения. */
class ModerationUpgradeTest {

    @Test
    void upgradeAndRestartKeepOldCardsTermsAndMoney() throws IOException {
        try (var postgres = EmbeddedPostgres.builder().start()) {
            DataSource source = postgres.getPostgresDatabase();
            var db = new JdbcTemplate(source);
            var baseline = flyway(source, "74");
            baseline.migrate();
            assertThat(baseline.info().current().getVersion().getVersion()).isEqualTo("74");
            long manager = seedV74(db);
            var before = oldRows(db, false);

            var upgrade = flyway(source, "77");
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(3);
            assertThat(upgrade.info().current().getVersion().getVersion()).isEqualTo("77");
            assertThat(oldRows(db, true)).isEqualTo(before);
            assertDefaults(db);

            assertThat(flyway(source, "77").migrate().migrationsExecuted).isZero();
            assertThat(oldRows(db, true)).isEqualTo(before);
            assertDefaults(db);

            // Проверяем запись новых полей в одной откатываемой транзакции.
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
                exerciseNewFields(db, manager);
                tx.setRollbackOnly();
            });
            assertThat(oldRows(db, true)).isEqualTo(before);
            assertDefaults(db);
        }
    }

    private static Flyway flyway(DataSource source, String target) {
        return Flyway.configure().dataSource(source).locations("classpath:db/migration").target(target).load();
    }

    private static long seedV74(JdbcTemplate db) {
        long customer = db.queryForObject("""
                insert into users (username, name, role) values ('customer@upgrade.test', 'Заказчик', 'CUSTOMER')
                returning id
                """, Long.class);
        long creator = db.queryForObject("""
                insert into users (username, name, role) values ('creator@upgrade.test', 'Автор', 'CREATOR')
                returning id
                """, Long.class);
        UUID campaign = UUID.randomUUID();
        UUID legacy = UUID.randomUUID();
        UUID pending = UUID.randomUUID();
        db.update("""
                insert into campaign (id, public_id, customer_id, title, description, status, rate_per_thousand_kopecks,
                                      min_paid_views, budget_kopecks, spent_kopecks, handed_off, transferred_budget_kopecks,
                                      created_at, updated_at)
                values (?, 'OVERV74', ?, 'Синтетический оффер', 'Тест', 'ACTIVE', 300, 1000, 100000, 4600,
                        true, 100000, now(), now())
                """, campaign, customer);
        // Старая работа без снимка, с частичным зачислением и отличной от текущей ставкой.
        db.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_key, video_url,
                        status, views, terms_source, base_rate_kopecks, terms_min_views, legacy_reserved_views,
                        legacy_reserved_kopecks, accrued_kopecks, credited_kopecks, created_at, updated_at)
                values (?, 'LEGACY74', ?, ?, 'TIKTOK', 'demo/old', 'https://example.test/old',
                        'APPROVED', 23000, 'LEGACY', 200, 100, 23000, 4600, 4600, 3000, now(), now())
                """, legacy, campaign, creator);
        db.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_key, video_url,
                        status, views, submitted_at, terms_source, base_rate_kopecks, terms_min_views,
                        stats_recording_key, created_at, updated_at)
                values (?, 'REVIEW74', ?, ?, 'TIKTOK', 'demo/review', 'https://example.test/review',
                        'PENDING', 12500, now(), 'SUBMISSION', 240, 500, 'stats-recordings/demo-v0.mp4', now(), now())
                """, pending, campaign, creator);
        db.update("insert into wallet (user_id, balance_kopecks) values (?, 0)", customer);
        long wallet = db.queryForObject("insert into wallet (user_id, balance_kopecks) values (?, 3000) returning id",
                Long.class, creator);
        long credit = db.queryForObject("""
                insert into wallet_transaction (wallet_id, public_id, campaign_id, type, status, amount_kopecks,
                                                 balance_after_kopecks, created_at)
                values (?, 'EARNING74', ?, 'EARNING', 'DONE', 3000, 3000, now()) returning id
                """, Long.class, wallet, campaign);
        db.update("insert into earning_source (credit_id, application_id, approved_at) values (?, ?, now())",
                credit, legacy);
        long manager = db.queryForObject("""
                insert into moderator (username, telegram_id, chat_id, utc_offset, work_from, work_to)
                values ('demo_moderator', 101, 101, '+00:00', 0, 0) returning id
                """, Long.class);
        db.update("""
                insert into moderation_assignment (application_id, application_public_id, moderator_id, status,
                        chat_id, message_id, with_video, video_file_id, stats_message_id, stats_file_id,
                        assigned_at, expires_at)
                values (?, 'REVIEW74', ?, 'ACTIVE', 101, 42, true, 'demo-clip', 42, 'demo-recording',
                        now(), now() + interval '30 minutes')
                """, pending, manager);
        return manager;
    }

    /** Сравниваем все прежние поля, в том числе даты, ключи вложений, версии и привязки проводок. */
    private static Map<String, List<String>> oldRows(JdbcTemplate db, boolean upgraded) {
        Map<String, List<String>> rows = new LinkedHashMap<>();
        for (String table : List.of("users", "wallet", "wallet_transaction", "earning_source", "campaign",
                "campaign_handoff", "application", "application_accrual_history", "moderator", "moderation_assignment")) {
            String projection = "to_jsonb(t)";
            if (upgraded && table.equals("application")) {
                projection += " - 'revision_requested_at' - 'revision_reason' - 'revision_count'";
            } else if (upgraded && table.equals("moderation_assignment")) {
                projection += " - 'revision_count' - 'awaiting_revision'";
            }
            rows.put(table, db.queryForList("select (" + projection + ")::text from " + table + " t order by 1",
                    String.class));
        }
        return rows;
    }

    private static void assertDefaults(JdbcTemplate db) {
        assertThat(db.queryForObject("""
                select count(*) from application where revision_requested_at is null
                  and revision_reason is null and revision_count = 0
                """, Long.class)).isEqualTo(2);
        assertThat(db.queryForObject("""
                select count(*) from moderation_assignment where status = 'ACTIVE'
                  and revision_count = 0 and not awaiting_revision
                """, Long.class)).isOne();
        for (String table : List.of("moderation_session", "moderation_session_item", "application_revision")) {
            assertThat(db.queryForObject("select count(*) from " + table, Long.class)).as(table).isZero();
        }
    }

    private static void exerciseNewFields(JdbcTemplate db, long manager) {
        var sessions = new ModerationSessions(db);
        assertThat(sessions.start(manager).label()).isEqualTo("Осталось 1 из 1");
        assertThat(db.update("update moderation_assignment set awaiting_revision = true where status = 'ACTIVE'"))
                .isOne();
        db.update("""
                insert into application_revision (application_id, revision_count, requested_at, reason, previous_recording_key)
                select id, 1, now(), 'Нужна дата', stats_recording_key from application where public_id = 'REVIEW74'
                """);
        db.update("""
                update application set revision_count = 1, revision_requested_at = now(), revision_reason = 'Нужна дата'
                where public_id = 'REVIEW74'
                """);
        db.update("""
                update moderation_assignment set awaiting_revision = false, status = 'REVISION', closed_at = now()
                where awaiting_revision
                """);
        assertThat(sessions.status(manager).exhausted()).isTrue();
        db.update("update application_revision set submitted_at = now(), new_recording_key = 'stats-recordings/demo-v1.mp4'");
        db.update("""
                update application set revision_requested_at = null, revision_reason = null,
                    stats_recording_key = 'stats-recordings/demo-v1.mp4' where public_id = 'REVIEW74'
                """);
        assertThat(sessions.status(manager).exhausted()).isTrue();
        assertThat(db.update("""
                insert into moderation_assignment (application_id, application_public_id, moderator_id, status,
                        chat_id, assigned_at, expires_at, revision_count)
                select id, public_id, ?, 'ACTIVE', 101, now(), now() + interval '30 minutes', revision_count
                from application where public_id = 'REVIEW74' and revision_count = 1
                """, manager)).isOne();
        assertThat(db.queryForObject("""
                select previous_recording_key from application_revision
                where revision_count = 1 and new_recording_key = 'stats-recordings/demo-v1.mp4'
                """, String.class)).isEqualTo("stats-recordings/demo-v0.mp4");
    }
}
