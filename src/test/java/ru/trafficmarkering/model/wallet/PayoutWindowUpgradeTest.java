package ru.trafficmarkering.model.wallet;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Непустая V78, вымышленные операции. Проверяем также запись из старого приложения после обновления. */
class PayoutWindowUpgradeTest {
    private static final Instant SUBMITTED = Instant.parse("2026-03-27T18:17:00Z");
    private static final Instant APPROVED = SUBMITTED.minus(Duration.ofDays(10));
    private static final String HISTORY = """
            select w.public_id, w.type, w.status, w.created_at, w.amount_kopecks, w.balance_after_kopecks,
                   t.payout_approved_at, t.commission_kopecks, f.credit_id, f.amount_kopecks as reserved
              from wallet_transaction w left join transfer t on t.transaction_id = w.id
              left join payout_funding f on f.payout_id = w.id
             where w.wallet_id = ? order by w.id
            """;

    @Test
    void migrationChangesOnlyThePendingPayoutWindowAndProtectsOldWriters() throws IOException {
        try (var postgres = EmbeddedPostgres.builder().start()) {
            var source = postgres.getPostgresDatabase();
            var db = new JdbcTemplate(source);
            Flyway.configure().dataSource(source).target("78").load().migrate();
            long wallet = db.queryForObject("""
                    with creator as (insert into users(username, name, role)
                        values ('timing@upgrade.test', 'Автор', 'CREATOR') returning id)
                    insert into wallet(user_id, balance_kopecks) select id, 10000 from creator returning id
                    """, Long.class);
            long credit = db.queryForObject("""
                    insert into wallet_transaction(wallet_id, public_id, type, status, amount_kopecks,
                        balance_after_kopecks, created_at) values (?, 'CREDIT79', 'EARNING', 'DONE', 50000, 50000, ?)
                    returning id
                    """, Long.class, wallet, Timestamp.from(APPROVED));
            long pending = insert(db, wallet, "OPEN79", "PAYOUT", "PENDING", 40000, APPROVED);
            long sent = insert(db, wallet, "SENT79", "PAYOUT", "SENT", 30000, APPROVED);
            long closed = insert(db, wallet, "CLOSED79", "PAYOUT", "CONFIRMED", 20000, null);
            insert(db, wallet, "OTHER79", "WITHDRAWAL", "PENDING", 10000, null);
            db.update("insert into payout_funding(payout_id, credit_id, amount_kopecks) values (?, ?, 10000)", pending, credit);
            var before = db.queryForList(HISTORY, wallet);

            var upgrade = Flyway.configure().dataSource(source).target("79").load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(db.queryForList(HISTORY, wallet)).isEqualTo(before);
            assertThat(db.queryForList("select transaction_id from transfer where payout_window_hours = 72", Long.class))
                    .containsExactly(pending);
            assertDeadline(db, pending, SUBMITTED.plus(Duration.ofHours(72)));
            assertDeadline(db, sent, APPROVED.plus(Duration.ofHours(168)));
            assertDeadline(db, closed, SUBMITTED.plus(Duration.ofHours(168)));
            assertThat(upgrade.migrate().migrationsExecuted).isZero();

            long rolling = insert(db, wallet, "ROLLING79", "PAYOUT", "PENDING", 0, APPROVED);
            db.update("update wallet_transaction set status = 'SENT' where id in (?, ?)", pending, rolling);
            assertDeadline(db, pending, SUBMITTED.plus(Duration.ofHours(72)));
            assertDeadline(db, rolling, SUBMITTED.plus(Duration.ofHours(72)));
            assertDeadline(db, sent, APPROVED.plus(Duration.ofHours(168)));
        }
    }

    private long insert(JdbcTemplate db, long wallet, String code, String type, String status, long balance, Instant approved) {
        long id = db.queryForObject("""
                insert into wallet_transaction(wallet_id, public_id, type, status, amount_kopecks,
                    balance_after_kopecks, created_at) values (?, ?, ?, ?, -10000, ?, ?) returning id
                """, Long.class, wallet, code, type, status, balance, Timestamp.from(SUBMITTED));
        db.update("insert into transfer(transaction_id, commission_kopecks, payout_approved_at) values (?, 1000, ?)",
                id, approved == null ? null : Timestamp.from(approved));
        return id;
    }

    private static void assertDeadline(JdbcTemplate db, long transaction, Instant expected) {
        var due = db.queryForObject("select " + PayoutTiming.DUE_SQL
                + " from wallet_transaction w join transfer t on t.transaction_id = w.id where w.id = ?",
                Timestamp.class, transaction);
        assertThat(due).isEqualTo(Timestamp.from(expected));
    }
}
