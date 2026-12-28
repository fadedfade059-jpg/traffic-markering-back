package ru.trafficmarkering.brand;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static ru.trafficmarkering.model.application.Platform.TIKTOK;
import static ru.trafficmarkering.model.application.Platform.INSTAGRAM;

class BrandOwnershipTest {
    private static EmbeddedPostgres pg;
    private static JdbcTemplate db;
    private static TransactionTemplate tx, competing;
    private final UUID campaign=UUID.randomUUID(),job=UUID.randomUUID(),video=UUID.randomUUID(),
            profile=UUID.randomUUID(),character=UUID.randomUUID(),original=UUID.randomUUID();

    @BeforeAll static void start() throws Exception {
        pg=EmbeddedPostgres.builder().start();
        var source=pg.getPostgresDatabase();
        db=new JdbcTemplate(source);
        var manager=new DataSourceTransactionManager(source);
        tx=new TransactionTemplate(manager);
        competing=new TransactionTemplate(manager);
        competing.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        db.execute("""
                create table brand_task(id uuid,campaign_id uuid,creator_id bigint,video_id uuid,status text,selected_platform text);
                create table brand_slot(task_id uuid,video_id uuid,profile_id uuid,platform text);
                create table brand_video(id uuid,character_id uuid,campaign_id uuid);
                create table brand_profile(id uuid,creator_id bigint,character_id uuid,account_id uuid,platform text,
                    external_id text,username text,archived boolean);
                create table social_account(id uuid primary key,user_id bigint,platform text,external_id text,
                    username text,display_name text,status text);
                """);
    }

    @AfterAll static void close() throws Exception { if (pg!=null) pg.close(); }

    @BeforeEach void fixture() {
        db.execute("truncate brand_task,brand_slot,brand_video,brand_profile,social_account");
        db.update("insert into brand_task values(?,?,12,?,'SUBMITTED','TIKTOK')",job,campaign,video);
        db.update("insert into brand_slot values(?,?,?,'TIKTOK')",job,video,profile);
        db.update("insert into brand_video values(?,?,?)",video,character,campaign);
        db.update("insert into brand_profile values(?,12,?,?,'TIKTOK','fixed-id','previous',true)",profile,character,original);
    }

    private void connect(UUID id,long owner) {
        db.update("insert into social_account values(?,?,'TIKTOK','fixed-id','renamed',null,'ACTIVE')",id,owner);
    }

    private void expectLocked(String sql) {
        var failure=catchThrowableOfType(()->competing.executeWithoutResult(status->{
            db.execute("set local lock_timeout='150ms'");
            db.update(sql);
        }),DataAccessException.class);
        assertThat(failure).as(sql).isNotNull();
        assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                cause->assertThat(cause.getSQLState()).isEqualTo("55P03"));
    }

    @Test void linkAndOwnerCannotChangeDuringSettlementButAreRecheckedAfterCommit() {
        connect(original,12);
        tx.executeWithoutResult(status->{
            assertThat(BrandOwnership.require(db,campaign,12L,job,TIKTOK)).isEqualTo("fixed-id");
            expectLocked("delete from social_account");
            expectLocked("update social_account set user_id=13");
            expectLocked("update brand_profile set external_id='impostor'");
            expectLocked("delete from brand_slot");
        });
        assertThat(db.update("update social_account set status='REVOKED'")).isOne();
        tx.executeWithoutResult(status->{
            assertThat(BrandOwnership.connected(db,campaign,12L,job,TIKTOK)).isFalse();
            assertThatThrownBy(()->BrandOwnership.require(db,campaign,12L,job,TIKTOK))
                    .isInstanceOf(IllegalArgumentException.class);
        });
    }

    @Test void restoreRequiresUnambiguousActiveOwnerAndPreservesArchiveAcrossRollbackAndRetry() {
        var one=UUID.randomUUID();
        var two=UUID.randomUUID();
        connect(one,12);
        connect(two,12);
        tx.executeWithoutResult(status->{
            assertThatThrownBy(()->BrandOwnership.reconnect(db,campaign,12L,job,TIKTOK,null))
                    .isInstanceOf(IllegalArgumentException.class);
            BrandOwnership.reconnect(db,campaign,12L,job,TIKTOK,one);
            assertThat(BrandOwnership.connected(db,campaign,12L,job,TIKTOK)).isTrue();
            status.setRollbackOnly();
        });
        assertThat(db.queryForObject("select account_id from brand_profile",UUID.class)).isEqualTo(original);
        db.update("update social_account set user_id=13 where id=?",two);
        tx.executeWithoutResult(status->{
            assertThatThrownBy(()->BrandOwnership.reconnect(db,campaign,12L,job,TIKTOK,one))
                    .isInstanceOf(IllegalArgumentException.class);
            db.update("delete from social_account where id=?",two);
            assertThatThrownBy(()->BrandOwnership.reconnect(db,campaign,13L,job,TIKTOK,null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->BrandOwnership.reconnect(db,campaign,12L,job,INSTAGRAM,null))
                    .isInstanceOf(IllegalArgumentException.class);
            BrandOwnership.reconnect(db,campaign,12L,job,TIKTOK,null);
            BrandOwnership.reconnect(db,campaign,12L,job,TIKTOK,null);
            assertThat(db.queryForMap("select * from brand_profile")).containsEntry("account_id",one)
                    .containsEntry("archived",true).containsEntry("username","renamed").containsEntry("external_id","fixed-id");
        });
    }
}
