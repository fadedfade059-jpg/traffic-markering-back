package ru.trafficmarkering.it;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BrandUpgradeTest {
    @Test
    void upgradingV77PreservesExistingWorkBalancesAndDeadlinesAndCanBeAppliedAgain() throws IOException {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            var source = pg.getPostgresDatabase();
            Flyway.configure().dataSource(source).target("77").load().migrate();
            JdbcTemplate db = new JdbcTemplate(source);
            Long owner = db.queryForObject("""
                    insert into users(username, name, role) values ('owner@it.test','Test owner','CUSTOMER') returning id
                    """, Long.class);
            Long creator = db.queryForObject("""
                    insert into users(username, name, role) values ('author@it.test','Test creator','CREATOR') returning id
                    """, Long.class);
            UUID regular = UUID.randomUUID(), brand = UUID.randomUUID(), video = UUID.randomUUID();
            UUID character = UUID.randomUUID(), profile = UUID.randomUUID(), task = UUID.randomUUID();
            db.update("""
                    insert into campaign (id, public_id, customer_id, title, description, rate_per_thousand_kopecks,
                        budget_kopecks, spent_kopecks, status, brand_accounts, min_paid_views, max_paid_views)
                    values (?, 'PREVIOUS', ?, 'Ordinary', 'Fixture', 999, 1000000, 734, 'ACTIVE', false, 300, 5000),
                           (?, 'BRANDS', ?, 'Brand', 'Fixture', 999, 1000000, 0, 'ACTIVE', true, 300, 5000)
                    """, regular, owner, brand, owner);
            db.update("""
                    insert into application (id, public_id, campaign_id, creator_id, status, platform, video_key,
                        video_url, terms_source, base_rate_kopecks, terms_min_views, terms_max_views,
                        views, accrued_kopecks, credited_kopecks, submitted_at, moderated_at)
                    values (?, 'PREWORK', ?, ?, 'APPROVED','TIKTOK','fixture-old','https://example.test/old',
                        'LEGACY', 367, 150, 2000, 2000, 734, 300, now()-interval '3 days', now()-interval '2 days')
                    """, UUID.randomUUID(), regular, creator);
            db.update("""
                    insert into brand_character(id,campaign_id,name,bio,instructions,examples,avatars,enabled)
                    values (?,?,'Synthetic fixture','','','','',true)
                    """, character, brand);
            db.update("""
                    insert into brand_video(id,campaign_id,character_id,title,file_key,fingerprint)
                    values (?,?,?,'Ad fixture','test.mp4','test')
                    """, video, brand, character);
            db.update("""
                    insert into brand_profile(id,creator_id,character_id,account_id,platform,external_id,username,archived)
                    values (?,?,?,?,'TIKTOK','test-id','test-name',true)
                    """, profile, creator, character, UUID.randomUUID());
            db.update("insert into brand_series(campaign_id,creator_id,goal,bonus) values (?,?,2,900)", brand, creator);
            db.update("""
                    insert into brand_task(id,campaign_id,creator_id,video_id,status,rate,cap,bonus,goal,delay,
                        min_views,max_views,created_at,expires_at,captured_at,selected_platform)
                    values (?,?,?,?,'REVIEW',401,1000,900,2,6,123,4567,now()-interval '7 days',
                        now()-interval '6 days',now()-interval '1 minute','TIKTOK')
                    """, task, brand, creator, video);
            db.update("insert into brand_slot(task_id,video_id,platform,profile_id,slot) values (?,?,'TIKTOK',?,1)",
                    task, video, profile);
            db.update("""
                    insert into brand_post(task_id,platform,url,video_key,published_at,views)
                    values (?,'TIKTOK','https://example.test/post','fixture-brand',now()-interval '167 hours',3100)
                    """, task);
            // The granted bonus belongs only to the second of two approved jobs. A third is pending moderation.
            addBrandWork(db,brand,creator,character,profile,"BRFIRST",16,1000,401,401,null);
            UUID bonusWork=addBrandWork(db,brand,creator,character,profile,"BRBONUS",13,2000,1702,500,900L);
            UUID manual=addBrandWork(db,brand,creator,character,profile,"BRPENDING",1,1500,0,0,null);
            db.update("update application_view_snapshot set source='MANUAL' where application_id=?",manual);
            db.update("update application set stats_recording_key='stats-recordings/legacy.mp4' where id=?",manual);
            db.update("update brand_series set awarded_id=? where campaign_id=? and creator_id=?",bonusWork,brand,creator);
            db.update("update campaign set spent_kopecks=2103 where id=?",brand);
            addWalletHistory(db,owner,creator,regular,brand);
            assertTotals(db);
            db.update("""
                    insert into campaign_material (campaign_id,position,kind,title,url) values
                    (?,0,'LINK','General','https://example.test/shared'),
                    (?,0,'LINK','Regular','https://example.test/regular')
                    """,brand,regular);
            var baseline=legacyRows(db);
            String snapshot = """
                    select row_to_json(a)::text as work,
                        (select json_agg(c order by c.id)::text from campaign c) as offers,
                        t.rate,t.cap,t.bonus,t.goal,t.delay,t.min_views,t.max_views,t.status,t.selected_platform,
                        t.created_at,t.expires_at,t.captured_at,p.published_at,p.views,p.video_key,
                        p.published_at+interval '168 hours' as deadline,s.goal as series_goal,s.bonus as series_bonus,
                        bp.archived,bp.external_id
                    from application a cross join brand_task t join brand_post p on p.task_id=t.id
                    join brand_series s on s.campaign_id=t.campaign_id and s.creator_id=t.creator_id
                    join brand_slot sl on sl.task_id=t.id join brand_profile bp on bp.id=sl.profile_id
                    where a.public_id='PREWORK' and t.id=?
                    """;
            var before = db.queryForMap(snapshot, task);
            assertThat(before).containsEntry("rate", 401L).containsEntry("archived", true);
            // A second physical database in the disposable cluster is the recovery point.
            var control = new JdbcTemplate(pg.getTemplateDatabase());
            control.execute("create database offer_v77_backup template postgres");
            var upgraded = Flyway.configure().dataSource(source).target("78").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            // Проверку контрольных сумм выполняем после всех миграций, включая более новые.
            assertThat(db.queryForMap(snapshot, task)).isEqualTo(before);
            assertThat(db.queryForObject("select verified from brand_post where task_id=?", Boolean.class, task)).isTrue();
            assertLegacyRows(db,baseline);
            assertThat(upgraded.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForMap(snapshot, task)).isEqualTo(before);
            var latest = Flyway.configure().dataSource(source).load();
            latest.migrate();
            latest.validate();
            assertThat(latest.info().pending()).isEmpty();
            assertThat(db.queryForObject("select count(*) from campaign_material where character_id is null",
                    Long.class)).isEqualTo(2L);
            assertLegacyProof(db,manual);
            assertThat(db.queryForObject("select count(*) from brand_post where verified",Long.class)).isEqualTo(4L);
            assertLegacyRows(db,baseline);
            assertThat(latest.migrate().migrationsExecuted).isZero();
            latest.validate();
            assertThat(db.queryForMap(snapshot, task)).isEqualTo(before);
            assertLegacyRows(db,baseline);
            // Restore separately, without modifying either the recovery point or the upgraded database.
            control.execute("create database offer_recovered template offer_v77_backup");
            var restored=pg.getDatabase("postgres","offer_recovered");
            var recovered=new JdbcTemplate(restored);
            assertThat(recovered.queryForObject("select current_database()",String.class)).isEqualTo("offer_recovered");
            assertThat(recovered.queryForObject("select count(*) from flyway_schema_history where version='78'",Long.class)).isZero();
            assertLegacyRows(recovered,baseline);
            var replay=Flyway.configure().dataSource(restored).load();
            replay.migrate();
            replay.validate();
            assertLegacyRows(recovered,baseline);
            assertThat(replay.migrate().migrationsExecuted).isZero();
            assertLegacyProof(recovered,manual);
            ru.trafficmarkering.brand.LegacyEvidenceFixture.exercise(recovered,manual);
            assertLegacyRows(recovered,baseline);
            assertLegacyProof(recovered,manual);
        }
    }

    private void assertLegacyProof(JdbcTemplate db,UUID manual) {
        assertThat(db.queryForMap("""
                select a.stats_recording_key,m.views,cp.recording_key,cp.needs_replacement,cp.revision
                from application a join brand_task t on t.id=a.brand_task_id
                join application_view_snapshot m on m.id=a.billing_snapshot_id
                join brand_current_proof cp on cp.application_id=a.id and cp.task_id=t.id and cp.snapshot_id=m.id
                where a.id=? and t.status='SUBMITTED' and a.status='PENDING' and m.source='MANUAL'
                    and m.captured_at=t.captured_at and t.selected_platform=a.platform
                """,manual)).containsEntry("stats_recording_key","stats-recordings/legacy.mp4")
                .containsEntry("views",1500L).containsEntry("recording_key",null)
                .containsEntry("needs_replacement",true).containsEntry("revision",0);
        for (String table:List.of("brand_recording","brand_proof_replacement","brand_proof_check")) {
            assertThat(db.queryForObject("select count(*) from "+table,Long.class)).as(table).isZero();
        }
    }

    private UUID addBrandWork(JdbcTemplate db,UUID campaign,long creator,UUID character,UUID profile,
                              String key,int ageDays,long views,long accrued,long credited,Long bonus) {
        UUID video=UUID.randomUUID(), task=UUID.randomUUID(), work=UUID.randomUUID();
        boolean approved=accrued>0;
        db.update("""
                insert into brand_video(id,campaign_id,character_id,title,file_key,fingerprint)
                values (?,?,?,'Synthetic advertising',?,?)
                """,video,campaign,character,"brand/"+campaign+"/"+video+".mp4",key+":5000");
        db.update("""
                insert into brand_task(id,campaign_id,creator_id,video_id,status,rate,cap,bonus,goal,delay,
                    min_views,max_views,created_at,expires_at,captured_at,selected_platform,views)
                select ?,?,?,?,?,401,1000,900,2,6,123,4567,started,started+interval '24 hours',
                    started+interval '9 hours','TIKTOK',?
                from (select now()-?*interval '1 day' as started) s
                """,task,campaign,creator,video,approved?"APPROVED":"SUBMITTED",views,ageDays);
        db.update("insert into brand_slot(task_id,video_id,platform,profile_id,slot) values (?,?,'TIKTOK',?,1)",
                task,video,profile);
        db.update("""
                insert into brand_post(task_id,platform,url,video_key,published_at,views)
                select id,'TIKTOK',?,?,created_at+interval '1 hour',views from brand_task where id=?
                ""","https://example.test/"+key,key,task);
        db.update("""
                insert into application(id,public_id,campaign_id,creator_id,status,platform,video_key,video_url,
                    terms_source,base_rate_kopecks,terms_min_views,terms_max_views,terms_max_reward_kopecks,
                    views,billing_views,submitted_at,created_at,video_published_at,moderated_at,brand_task_id,brand_bonus_kopecks)
                select ?,?,t.campaign_id,t.creator_id,?,p.platform,p.video_key,p.url,'SUBMISSION',t.rate,t.min_views,
                    t.max_views,t.cap,t.views,t.views,t.captured_at,t.captured_at,p.published_at,
                    case when ? then t.created_at+interval '2 days' end,t.id,?
                from brand_task t join brand_post p on p.task_id=t.id where t.id=?
                """,work,key,approved?"APPROVED":"PENDING",approved,bonus,task);
        db.update("update brand_task set application_id=? where id=?",work,task);
        db.update("""
                insert into application_view_snapshot(application_id,captured_at,views,source)
                select id,submitted_at,views,'TEST' from application where id=?
                """,work);
        db.update("""
                update application a set billing_snapshot_id=s.id,accrued_kopecks=?,credited_kopecks=?
                from application_view_snapshot s where s.application_id=a.id and a.id=?
                """,accrued,credited,work);
        return work;
    }

    private void addWalletHistory(JdbcTemplate db,long owner,long creator,UUID regular,UUID brand) {
        db.update("""
                insert into wallet(user_id,balance_kopecks,created_at,updated_at)
                values (?,700,now()-interval '21 days',now()-interval '18 days'),
                       (?,251,now()-interval '20 days',now()-interval '4 hours')
                """,owner,creator);
        db.update("""
                insert into wallet_transaction(public_id,wallet_id,type,status,amount_kopecks,balance_after_kopecks,campaign_id,created_at)
                select t.ref,w.id,t.kind,t.state,t.amount,t.balance,t.offer,now()-t.age
                from wallet w join (values
                    (?, 'FUND', 'ADMIN_CREDIT','DONE',2000700,2000700,null, interval '20 days'),
                    (?, 'REGALLOC', 'ALLOCATION','DONE',-1000000,1000700,?::uuid,interval '19 days'),
                    (?, 'BRALLOC', 'ALLOCATION','DONE',-1000000,700,?::uuid,interval '18 days'),
                    (?, 'REGCREDIT', 'EARNING','DONE',300,300,null,interval '18 hours'),
                    (?, 'BRCREDIT1', 'EARNING','DONE',401,701,null,interval '17 hours'),
                    (?, 'BRCREDIT2', 'EARNING','DONE',500,1201,null,interval '16 hours'),
                    (?, 'HELD1', 'PAYOUT','PENDING',-600,601,null,interval '8 hours'),
                    (?, 'HELD2', 'PAYOUT','PENDING',-350,251,null,interval '4 hours')
                ) t(user_id,ref,kind,state,amount,balance,offer,age) on w.user_id=t.user_id
                order by t.age desc
                """,owner,owner,regular,owner,brand,creator,creator,creator,creator,creator);
        db.update("""
                insert into earning_source(credit_id,application_id,approved_at)
                select wt.id,a.id,a.moderated_at from (values
                    ('REGCREDIT','PREWORK'),('BRCREDIT1','BRFIRST'),('BRCREDIT2','BRBONUS')
                ) refs(credit,work) join wallet_transaction wt on wt.public_id=refs.credit
                join application a on a.public_id=refs.work
                """);
        db.update("""
                update wallet_transaction wt set campaign_id=a.campaign_id
                from earning_source e join application a on a.id=e.application_id where e.credit_id=wt.id
                """);
        db.update("""
                insert into payout_funding(payout_id,credit_id,amount_kopecks)
                select p.id,c.id,f.amount from (values
                    ('HELD1','REGCREDIT',300),('HELD1','BRCREDIT1',300),
                    ('HELD2','BRCREDIT1',101),('HELD2','BRCREDIT2',249)
                ) f(payout,credit,amount) join wallet_transaction p on p.public_id=f.payout
                join wallet_transaction c on c.public_id=f.credit
                """);
        // No real recipient, keys, requests to a payment processor or transaction broadcasts.
        db.update("""
                insert into transfer(transaction_id,created_at,updated_at,payout_approved_at,network)
                select p.id,p.created_at,p.created_at,min(s.approved_at),'TRC20'
                from wallet_transaction p join payout_funding f on f.payout_id=p.id
                join earning_source s on s.credit_id=f.credit_id group by p.id
                """);
    }

    private void assertTotals(JdbcTemplate db) {
        assertThat(db.queryForMap("""
                select sum(accrued_kopecks)::bigint as accrued,sum(credited_kopecks)::bigint as credited,
                    sum(brand_bonus_kopecks)::bigint as bonus,count(*) filter(where status='PENDING') as pending,
                    count(*) filter(where brand_task_id is not null and status='APPROVED') as approved_brand,
                    count(*) filter(where credited_kopecks>0 and credited_kopecks<accrued_kopecks) as partial
                from application
                """)).containsEntry("accrued",2837L).containsEntry("credited",1201L).containsEntry("bonus",900L)
                .containsEntry("pending",1L).containsEntry("approved_brand",2L).containsEntry("partial",2L);
        assertThat(db.queryForMap("""
                select sum(wt.amount_kopecks)::bigint as net,
                    sum(wt.amount_kopecks) filter(where wt.type='EARNING')::bigint as earnings,
                    sum(-wt.amount_kopecks) filter(where wt.type='PAYOUT' and wt.status='PENDING')::bigint as reserved,
                    (select sum(balance_kopecks)::bigint from wallet) as balance,
                    (select sum(amount_kopecks)::bigint from payout_funding) as allocated,
                    (select count(*) from transfer) as transfers
                from wallet_transaction wt
                """)).containsEntry("net",951L).containsEntry("balance",951L).containsEntry("earnings",1201L)
                .containsEntry("reserved",950L).containsEntry("allocated",950L).containsEntry("transfers",2L);
        assertThat(db.queryForObject("""
                select count(*) from (
                    select w.id from wallet w join wallet_transaction t on t.wallet_id=w.id
                    group by w.id having sum(t.amount_kopecks)<>w.balance_kopecks
                    union all
                    select p.id from wallet_transaction p left join payout_funding f on f.payout_id=p.id
                    where p.type='PAYOUT' group by p.id having coalesce(sum(f.amount_kopecks),0)<>-p.amount_kopecks
                    union all
                    select t.id from wallet_transaction t join payout_funding f on f.credit_id=t.id
                    group by t.id having sum(f.amount_kopecks)>t.amount_kopecks
                ) discrepancies
                """,Long.class)).isZero();
    }

    private record HistoricalRows(String query,List<String> rows) {}

    /** Compare every V77 column, including IDs, timestamps, links, balances and version counters.
        Later additive columns are deliberately outside the historical projection. */
    private Map<String,HistoricalRows> legacyRows(JdbcTemplate db) {
        var before=new LinkedHashMap<String,HistoricalRows>();
        for (String table:List.of("users","campaign","campaign_material","application","application_view_snapshot","application_accrual_history",
                "brand_character","brand_video","brand_profile","brand_task","brand_slot","brand_post","brand_series",
                "wallet","wallet_transaction","earning_source","transfer","payout_funding")) {
            String columns=db.queryForObject("""
                    select string_agg(quote_ident(column_name),',' order by ordinal_position)
                    from information_schema.columns where table_schema='public' and table_name=?
                    """,String.class,table);
            assertThat(columns).as(table).isNotBlank();
            String query="select to_jsonb(v77)::text from (select "+columns+" from "+table+") v77 order by 1";
            var rows=db.queryForList(query,String.class);
            assertThat(rows).as(table).isNotEmpty();
            before.put(table,new HistoricalRows(query,rows));
        }
        return before;
    }

    private void assertLegacyRows(JdbcTemplate db,Map<String,HistoricalRows> expected) {
        expected.forEach((name,history)->assertThat(db.queryForList(history.query(),String.class))
                .as("V77 data in %s",name).isEqualTo(history.rows()));
        assertTotals(db);
    }
}
