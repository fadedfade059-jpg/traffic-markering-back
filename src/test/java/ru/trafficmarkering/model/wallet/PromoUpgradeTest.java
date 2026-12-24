package ru.trafficmarkering.model.wallet;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class PromoUpgradeTest {
    private static final String STATE="""
            SELECT w.user_id,w.balance_kopecks,t.public_id,t.type,t.status,t.created_at,t.amount_kopecks,
                t.balance_after_kopecks,f.commission_kopecks,f.tron_address,f.network_fee_kopecks
              FROM wallet w JOIN wallet_transaction t ON t.wallet_id=w.id
              LEFT JOIN transfer f ON f.transaction_id=t.id ORDER BY t.id
            """;

    @Test
    void preserveExistingTransactionsAndRoutingUntilTheFirstConfirmedChange() throws IOException {
        try(var pg=EmbeddedPostgres.builder().start()) {
            var source=pg.getPostgresDatabase();
            var db=new JdbcTemplate(source);
            Flyway.configure().dataSource(source).target("79").load().migrate();
            db.update("""
                    INSERT INTO users(username,name,role) VALUES
                    ('promo-c@it.test','Автор','CREATOR'),('promo-a@it.test','Заказчик','CUSTOMER')
                    """);
            db.update("""
                    INSERT INTO wallet(user_id,balance_kopecks)
                    SELECT id,CASE WHEN role='CREATOR' THEN 5000 ELSE 10000 END
                    FROM users WHERE username IN ('promo-c@it.test','promo-a@it.test')
                    """);
            db.update("""
                    INSERT INTO wallet_transaction(wallet_id,public_id,type,status,amount_kopecks,balance_after_kopecks)
                    SELECT w.id,s.pid,s.kind,s.state,s.value,s.after_value FROM wallet w JOIN users u ON u.id=w.user_id
                    JOIN (VALUES('promo-c@it.test','PAYHOLD1','EARNING','DONE',7000,7000),
                        ('promo-c@it.test','PAYOPEN1','PAYOUT','PENDING',-2000,5000),
                        ('promo-a@it.test','TOPCLOSE','TOP_UP','CONFIRMED',10000,10000),
                        ('promo-a@it.test','TOPOPEN1','TOP_UP','PENDING',20000,10000))
                    AS s(email,pid,kind,state,value,after_value) ON u.username=s.email
                    """);
            db.update("""
                    INSERT INTO transfer(transaction_id,commission_kopecks,tron_address)
                    SELECT id,abs(amount_kopecks)/10,'TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE'
                    FROM wallet_transaction WHERE type IN ('PAYOUT','TOP_UP')
                    """);
            var before=db.queryForList(STATE);
            assertThat(before).hasSize(4);
            var upgrade=Flyway.configure().dataSource(source).target("81").load();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(2);
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForList(STATE)).isEqualTo(before);
            assertThat(db.queryForList("select * from promo_code")).isEmpty();
            assertThat(db.queryForList("select * from promo_discount")).isEmpty();
            assertThat(db.queryForObject("select version=0 and address is null from top_up_address",Boolean.class)).isTrue();
        }
    }
}
