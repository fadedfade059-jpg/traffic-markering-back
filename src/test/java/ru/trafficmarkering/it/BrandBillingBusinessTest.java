package ru.trafficmarkering.it;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.brand.BrandBilling;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.util.VideoUrls;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrandBillingBusinessTest extends CreatorFlowSupport {
    @Autowired BrandBilling billing;
    @Autowired EntityManager entities;
    @Autowired TransactionTemplate tx;
    @Autowired GetterCampaign campaigns;

    @Test
    void preservesSeriesAcrossCharactersAndSettlesEachApplicationOnce() {
        Actor owner = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        postAs(creator.token(), Map.of("campaignId", campaign), "/api/applications")
                .andExpect(status().isConflict());
        UUID first = submit(campaign, creator, 1_249, 500, Duration.ZERO);
        UUID second = submit(campaign, creator, 50_000, 900, Duration.ZERO);
        // Один резерв за серию. Условие второй героини его не меняет.
        assertThat(billing.reserved(campaign)).isEqualTo(2_500);
        decide(owner, first, "APPROVED", null).andExpect(status().isOk());
        assertThat(billing.reserved(campaign)).isEqualTo(1_500);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(500);
        decide(owner, second, "APPROVED", null).andExpect(status().isOk());
        decide(owner, second, "APPROVED", null).andExpect(status().isConflict());
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select brand_bonus_kopecks from application where id=?", second)).isEqualTo(500);
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
        UUID third = submit(campaign, creator, 1_249, 900, Duration.ZERO);
        assertThat(billing.reserved(campaign)).isEqualTo(1_000);
        decide(owner, third, "REJECTED", "Другой ролик").andExpect(status().isOk());
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select spent_kopecks from campaign where id=?", campaign)).isEqualTo(2_000);
    }

    @Test
    void cannotReleasePendingPaymentOrSeriesUntilRejection() {
        Actor owner = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        UUID work = submit(campaign, creator, 10_000, 12_000, Duration.ZERO);
        Map<String, Object> update = campaignFields();
        update.put("brandAccounts", true);
        update.put("budgetKopecks", 10_000L);
        putAs(owner.token(), update, "/api/campaigns/{id}", campaign).andExpect(status().isBadRequest());
        deleteAs(owner.token(), "/api/campaigns/{id}", campaign).andExpect(status().isConflict());
        assertThat(longColumn("select budget_kopecks from campaign where id=?", campaign)).isEqualTo(BUDGET);
        assertThat(billing.reserved(campaign)).isEqualTo(13_000L);
        decide(owner, work, "REJECTED", "Не выполнены условия").andExpect(status().isOk());
        putAs(owner.token(), update, "/api/campaigns/{id}", campaign).andExpect(status().isOk());
        assertThat(longColumn("select budget_kopecks from campaign where id=?", campaign)).isEqualTo(10_000L);
        assertThat(billing.reserved(campaign)).isZero();
    }

    @Test
    void deadlineAndBudgetAreExclusiveGuardsAndRollbackTheWholeTransaction() {
        Actor owner = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID campaign = launchCampaign(owner, Map.of("brandAccounts", true));
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, BUDGET, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("бюджета");
        assertThatThrownBy(() -> submit(campaign, creator, 10_000, 500, Duration.ofDays(7)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("время");
        assertThat(billing.reserved(campaign)).isZero();
        assertThat(longColumn("select count(*) from brand_series where campaign_id=?", campaign)).isZero();
    }

    /** Только внешняя площадка заменена заранее зарегистрированной ссылкой. */
    private UUID submit(UUID campaignId, Actor actor, long views, long bonus, Duration age) {
        return tx.execute(ignored -> {
            Campaign campaign = campaigns.getByIdForUpdate(campaignId).orElseThrow();
            User creator = entities.find(User.class, actor.id());
            billing.requireBudget(campaign, actor.id(), 1_000, 2, bonus);
            UUID character = UUID.randomUUID(), video = UUID.randomUUID(), profile = UUID.randomUUID();
            UUID task = UUID.randomUUID();
            String url = shortsUrl();
            Platform platform = Platform.YOUTUBE_SHORTS;
            Instant published = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            jdbc.update("""
                    insert into brand_character(id,campaign_id,name,bio,instructions,examples,avatars,enabled)
                    values(?,?,?,'','','','',true)
                    """, character, campaignId, character.toString());
            jdbc.update("""
                    insert into brand_video(id,campaign_id,character_id,title,file_key,fingerprint)
                    values(?,?,?,'Видео',?,?)
                    """, video, campaignId, character, video.toString(), video.toString());
            jdbc.update("""
                    insert into brand_profile(id,creator_id,character_id,account_id,platform,external_id,username)
                    values(?,?,?,?,?,?,'creator')
                    """, profile, actor.id(), character, UUID.randomUUID(), platform.name(), profile.toString());
            jdbc.update("""
                    insert into brand_task(id,campaign_id,creator_id,video_id,status,rate,cap,bonus,goal,delay,created_at,expires_at)
                    values(?,?,?,?,'PUBLISHED',401,1000,?,2,0,now(),now()+interval '24 hours')
                    """, task, campaignId, actor.id(), video, bonus);
            jdbc.update("insert into brand_slot(task_id,video_id,platform,profile_id,slot) values(?,?,?,?,1)",
                    task, video, platform.name(), profile);
            jdbc.update("insert into brand_post(task_id,platform,url,video_key,published_at) values(?,?,?,?,?)",
                    task, platform.name(), url, VideoUrls.videoKey(platform, url), Timestamp.from(published));
            Application work = billing.submit(campaign, creator, task, url, platform, published, views,
                    published.plus(age), null);
            entities.flush();
            jdbc.update("update brand_task set status='SUBMITTED', application_id=? where id=?", work.getId(), task);
            return work.getId();
        });
    }
}
