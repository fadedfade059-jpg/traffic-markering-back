package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.brand.BrandAssignments;
import ru.trafficmarkering.service.studio.telegram.StudioBot;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.service.scrape.*;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrandAccountsBusinessTest extends CreatorFlowSupport {
    @MockBean ScrapeCreatorsApi api;
    @MockBean ru.trafficmarkering.brand.BrandProfileCheck profiles;
    @MockBean S3Client s3;
    @Autowired BrandAssignments assignments;
    @Autowired ru.trafficmarkering.brand.BrandScrapeQuota quota;
    @Autowired StudioBot bot;
    @MockBean TelegramClient telegram;
    Actor owner,creator;
    UUID campaign;
    String ch;
    static final String YT="YOUTUBE_SHORTS", TT="TIKTOK", IG="INSTAGRAM";
    static final List<String> ALL=List.of(YT,TT,IG);

    @BeforeEach
    void prepare() {
        when(profiles.confirmedAbsent(any())).thenReturn(true);
        owner=fundedCustomer(FUNDS);
        creator=newCreator();
        campaign=launchCampaign(owner,Map.of("brandAccounts",true));
        when(s3.headObject(any(HeadObjectRequest.class))).thenAnswer(i->{
            String key=i.getArgument(0,HeadObjectRequest.class).key();
            return HeadObjectResponse.builder().contentType(key.endsWith(".jpg")?"image/jpeg":"video/mp4")
                    .contentLength(5000L).eTag(key).build();
        });
        when(s3.copyObject(any(CopyObjectRequest.class))).thenAnswer(i->CopyObjectResponse.builder()
                .copyObjectResult(CopyObjectResult.builder().eTag(i.getArgument(0,CopyObjectRequest.class).copySourceIfMatch()).build()).build());
        String avatar=act(owner,"upload",Map.of("filename","ava.jpg","contentType","image/jpeg")).path("key").asText();
        ch=act(owner,"character",Map.of("name","Кира","avatarKeys",List.of(avatar),"bio","ИИ-персонаж",
                "examples","Пример","instructions","Правила","rate",300)).at("/characters/0/id").asText();
        assertThat(ch).hasSize(36);
        act(owner,"settings",Map.of("cap",2000,"goal",3,"bonus",100,"delay",0));
    }

    private Resp post(Actor user,String op,Map<String,?> args) {
        return postAs(user.token(),args,"/api/brand/{id}/{op}",campaign,op);
    }
    private JsonNode act(Actor user,String op,Map<String,?> args) {
        return post(user,op,args).andExpect(status().isOk()).json();
    }
    private JsonNode view(Actor user) {
        return getAs(user.token(),"/api/brand/{id}",campaign).andExpect(status().isOk()).json();
    }
    private String add() {
        String key=act(owner,"upload",Map.of("contentType","video/mp4","filename","roll.mp4")).get("key").asText();
        var body=Map.of("title","Готовый ролик","characterId",ch,"key",key);
        String id=act(owner,"video",body).get("id").asText();
        assertThat(act(owner,"video",body).get("id").asText()).isEqualTo(id);
        return id;
    }
    private void connect(Actor user,String platform) {
        connectAccount(user,platform,1200L);
        UUID account=jdbc.queryForObject("select id from social_account where user_id=? and platform=?",UUID.class,user.id(),platform);
        act(user,"bind",Map.of("accountId",account,"characterId",ch));
    }
    private Map<String,Object> choice(String video,List<String> platforms) {
        return Map.of("videoId",video,"characterId",ch,"platforms",platforms);
    }
    private void scrape(long views) {
        doAnswer(i->new ScrapeVideo(jdbc.queryForObject(
                "select external_id from social_account where user_id=? and platform=?",String.class,
                creator.id(),i.getArgument(0).toString()),"creator"+creator.id(),views,10L,2L,0L,0L,
                jdbc.queryForObject("select max(created_at) from brand_task where creator_id=?",
                        java.sql.Timestamp.class,creator.id()).toInstant())).when(api).video(any(),anyString());
    }
    private void approve(String job,String platform) {
        String key=jdbc.queryForObject("select video_key from brand_post where task_id=? and platform=?",String.class,UUID.fromString(job),platform);
        postAs(superAdmin(),Map.of("platform",platform,"decision","MATCH","videoKey",key,
                "reason","Проверены исходник и рекламная маркировка"),"/api/brand/reviews/{id}",job).andExpect(status().isOk());
    }
    private Map<String,String> quote(String job,String platform) {
        var q=act(creator,"quote",Map.of("jobId",job,"platform",platform));
        return Map.of("jobId",job,"platform",platform,"quoteId",q.get("quoteId").asText());
    }
    private String reserve(String video,List<String> platforms) {
        return act(creator,"reserve",choice(video,platforms)).at("/jobs/0/id").asText();
    }

    @Test
    void lateBulkUploadsAndRateChangesDoNotNotifyInactiveCreators() {
        String second=act(owner,"character",Map.of("name","Мира","bio","ИИ-персонаж","rate",300))
                .at("/characters/1/id").asText();
        connect(creator,YT);
        connectAccount(creator,TT,1200L);
        UUID account=jdbc.queryForObject("select id from social_account where user_id=? and platform=?",
                UUID.class,creator.id(),TT);
        act(creator,"bind",Map.of("accountId",account,"characterId",second));
        jdbc.update("update brand_character set created_at=created_at-interval '30 days' where campaign_id=?",campaign);
        jdbc.update("""
                insert into studio_profile(user_id,telegram_id,telegram_linked_at) values(?,?,now()-interval '30 days')
                on conflict(user_id) do update set telegram_id=excluded.telegram_id,telegram_linked_at=excluded.telegram_linked_at
                """,creator.id(),8_000_000_000L+creator.id());
        var initial=view(creator).get("characters");
        assertThat(initial.size()).isEqualTo(2);
        for (var profile:initial) {
            assertThat(profile.get("chosen").asInt()).isOne();
            assertThat(profile.get("active").asInt()).isZero();
            assertThat(profile.get("available").asInt()).isZero();
            assertThat(profile.get("rate").asInt()).isEqualTo(300);
        }

        when(telegram.enabled()).thenReturn(true);
        clearInvocations(telegram);
        String queue="select id from task where type in ('NOTIFICATION','BROADCAST') order by id";
        String broadcasts="select id from broadcast order by id";
        var queued=jdbc.queryForList(queue);
        var sent=jdbc.queryForList(broadcasts);
        Runnable assertSilent=()->{
            verifyNoInteractions(telegram);
            assertThat(jdbc.queryForList(queue)).isEqualTo(queued);
            assertThat(jdbc.queryForList(broadcasts)).isEqualTo(sent);
        };
        for (String id:List.of(ch,second)) {
            for (int i=1;i<=3;i++) {
                String key=act(owner,"upload",Map.of("contentType","video/mp4","filename","clip"+i+".mp4"))
                        .get("key").asText();
                var receipt=act(owner,"video",Map.of("title","Реклама · ИИ-персонаж "+i,"key",key,
                        "characterId",id,"allowedPlatforms",List.of(id.equals(ch)?YT:TT)));
                assertThat(receipt.get("characterId").asText()).isEqualTo(id);
            }
        }
        assertSilent.run();
        for (String id:List.of(ch,second)) act(owner,"character",Map.of("id",id,"rate",450));
        var updated=view(creator);
        assertThat(updated.get("jobs").size()).isZero();
        assertThat(updated.get("characters").size()).isEqualTo(2);
        for (var profile:updated.get("characters")) {
            assertThat(profile.get("available").asInt()).isEqualTo(3);
            assertThat(profile.get("rate").asInt()).isEqualTo(450);
        }
        assertSilent.run();
    }

    @Test
    void uploadBookPublishAndFreezeOneOfThreePlatforms() {
        assertThat(getAs(creator.token(),"/api/brand").andExpect(status().isOk()).body()).contains(campaign.toString());
        assertThat(view(creator).path("videos").size()).isZero();
        post(creator,"upload",Map.of("contentType","video/mp4")).andExpect(status().isBadRequest());
        ALL.forEach(p->connect(creator,p));
        String first=add(),second=add(),third=add(),fourth=add();
        assertThat(act(owner,"library",Map.of("characterId",ch,"offset",1)).path("videos").size()).isEqualTo(3);
        assertThat(act(creator,"options",choice(first,ALL)).path("options").size()).isEqualTo(3);
        assertThat(act(creator,"options",choice(first,ALL)).at("/options/0/previewUrl").isNull()).isTrue();
        jdbc.update("update brand_video set preview_key='brand-previews/'||id||'.mp4' where campaign_id=?",campaign);
        assertThat(act(creator,"options",choice(first,ALL)).at("/options/0/previewUrl").asText()).contains("brand-previews/");
        String job=reserve(first,ALL);
        assertThat(view(creator).at("/jobs/0/downloadUrl").asText()).contains("brand/").doesNotContain("brand-previews/");
        reserve(second,ALL);
        reserve(third,ALL);
        post(creator,"reserve",choice(fourth,ALL)).andExpect(status().isBadRequest());
        assertThat(view(creator).path("pending").asInt()).isEqualTo(3);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(6100);
        scrape(1000);
        var link=Map.of("jobId",job,"platform",YT,"url",shortsUrl());
        assertThat(act(creator,"publish",link).get("pending").asInt()).isEqualTo(3);
        assertThat(act(creator,"publish",link).at("/jobs/2/links/0/verified").asBoolean()).isFalse();
        approve(job,YT);
        assertThat(view(creator).get("pending").asInt()).isEqualTo(2);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(6100);
        reserve(fourth,ALL);
        act(creator,"publish",Map.of("jobId",job,"platform",TT,"url","https://www.tiktok.com/@kira/video/"+creator.id()+"12345678"));
        act(creator,"publish",Map.of("jobId",job,"platform",IG,"url","https://www.instagram.com/reel/kira"+creator.id()+"/?igsh=x"));
        approve(job,TT);
        approve(job,IG);
        scrape(7000);
        var q=quote(job,IG);
        scrape(18000);
        act(creator,"pay",q);
        post(creator,"pay",Map.of("jobId",job,"platform",TT)).andExpect(status().isBadRequest());
        assertThat(longColumn("select views from brand_task where id=?",UUID.fromString(job))).isEqualTo(7000);
        assertThat(act(owner,"stats",Map.of("days",7)).at("/stats/0/posts").asLong()).isEqualTo(3);
        assertThat(view(owner).at("/characters/0/active").asInt()).isEqualTo(1);
    }

    @Test
    void perPlatformCapacityAndExpiration() {
        String video=add();
        for (int i=0;i<3;i++) {
            var user=newCreator();
            connect(user,TT);
            act(user,"reserve",choice(video,List.of(TT)));
        }
        connect(creator,TT);
        assertThat(view(creator).at("/characters/0/available").asInt()).isZero();
        connect(creator,YT);
        assertThat(view(creator).at("/characters/0/available").asInt()).isEqualTo(1);
        post(creator,"reserve",choice(video,List.of(TT))).andExpect(status().isBadRequest());
        reserve(video,List.of(YT));
        reserve(add(),List.of(TT));
        reserve(add(),List.of(TT));
        jdbc.update("update brand_task set expires_at=now()-interval '1 minute' where campaign_id=?",campaign);
        assignments.expire();
        assignments.expire();
        assertThat(view(creator).path("blockedUntil").asText()).isNotEqualTo("null");
        assertThat(view(owner).at("/config/reserved").asLong()).isZero();
        assertThat(longColumn("select count(*) from brand_slot where video_id=?",UUID.fromString(video))).isZero();
        post(creator,"reserve",choice(video,List.of(TT))).andExpect(status().isBadRequest());
        act(creator,"archive",Map.of("profileId",view(creator).at("/profiles/0/id").asText()));
        act(owner,"toggle",Map.of("videoId",video,"enabled",false));
    }

    @Test
    void unknownPublicationNeedsInspectionWithoutStrike() {
        connect(creator,YT);
        UUID task=UUID.fromString(reserve(add(),List.of(YT)));
        when(profiles.confirmedAbsent(task)).thenReturn(false);
        jdbc.update("update brand_task set expires_at=now()-interval '10 minutes' where id=?",task);
        assignments.expire();
        assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("INSPECTION");
        assertThat(view(owner).at("/inspections/0/id").asText()).isEqualTo(task.toString());
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        post(creator,"resolve",Map.of("jobId",task)).andExpect(status().isBadRequest());
        post(owner,"resolve",Map.of("jobId",task)).andExpect(status().isBadRequest());
        assertThat(view(creator).path("pending").asInt()).isEqualTo(1);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        assertThat(longColumn("select count(*) from brand_penalty where creator_id=?",creator.id())).isZero();
    }

    @Test
    void deadlinesAndFailedMeasurement() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        scrape(1000);
        act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
        approve(job,YT);
        doThrow(new ScrapeCreatorsException(503,"timeout")).when(api).video(any(),anyString());
        var pay=quote(job,YT);
        assertThat(act(creator,"pay",pay).at("/jobs/0/status").asText()).isEqualTo("REVIEW");
        post(creator,"pay",Map.of("jobId",job,"platform",YT,"claimedViews",3000,
                "recordingKey","stats-recordings/"+UUID.randomUUID()+".mp4")).andExpect(status().isBadRequest());
        String proof=act(creator,"recording",Map.of("jobId",job,"platform",YT,"contentType","video/mp4")).get("key").asText();
        act(creator,"pay",Map.of("jobId",job,"platform",YT,"claimedViews",3000,"recordingKey",proof));
        reset(api);
        scrape(1000);
        String late=reserve(add(),List.of(YT));
        act(creator,"publish",Map.of("jobId",late,"platform",YT,"url",shortsUrl()));
        approve(late,YT);
        jdbc.update("update brand_post set published_at=now()-interval '168 hours' where task_id=?",UUID.fromString(late));
        jdbc.update("update brand_task set expires_at=now()-interval '6 days' where id=?",UUID.fromString(late));
        post(creator,"quote",Map.of("jobId",late,"platform",YT)).andExpect(status().isBadRequest());
        assignments.expire();
        assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("CLOSED");
    }

    @Autowired ru.trafficmarkering.config.FraudProperties limits;

    private String pendingPost() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        scrape(1100);
        act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
        UUID id=UUID.fromString(job);
        jdbc.update("update brand_task set created_at=now()-interval '168 hours',expires_at=now()-interval '144 hours' where id=?",id);
        jdbc.update("update brand_post set published_at=now()-interval '167 hours 59 minutes' where task_id=?",id);
        return job;
    }

    private void advanceBeyondWindow(UUID id) {
        jdbc.update("update brand_post set published_at=published_at-interval '7 minutes' where task_id=?",id);
        jdbc.update("update brand_task set captured_at=captured_at-interval '7 minutes' where id=?",id);
        jdbc.update("update brand_quote set captured_at=captured_at-interval '7 minutes',expires_at=expires_at-interval '7 minutes' where task_id=?",id);
        assignments.expire();
        assertThat(view(creator).path("pending").asInt()).isEqualTo(1);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
    }

    @Test
    void timelySnapshotWaitsForMatchWithoutGrowthOrEarlyRelease() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        scrape(4300);
        var q=quote(job,YT);
        assertThat(act(creator,"pay",q).at("/jobs/0/awaitingMatch").asBoolean()).isTrue();
        post(creator,"pay",q).andExpect(status().isBadRequest());
        reset(api);
        advanceBeyondWindow(id);
        approve(job,YT);
        verifyNoInteractions(api);
        assertThat(view(creator).path("pending").asInt()).isZero();
        assertThat(longColumn("""
                select count(*) from brand_task t join application a on a.id=t.application_id
                 join brand_quote q on q.task_id=t.id where t.id=? and a.views=4300 and t.views=a.views
                 and a.status='PENDING' and t.status='SUBMITTED' and a.submitted_at=q.captured_at
                 and coalesce(a.accrued_kopecks,0)=0 and coalesce(a.credited_kopecks,0)=0
                """,id)).isEqualTo(1);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
    }

    @Test
    void unavailableBeforeMatchBecomesVisibleReviewWithoutLateScrape() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        doThrow(new ScrapeCreatorsException(503,"timeout")).when(api).video(any(),anyString());
        act(creator,"pay",quote(job,YT));
        reset(api);
        advanceBeyondWindow(id);
        approve(job,YT);
        assignments.expire();
        assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("REVIEW");
        assertThat(getAs(superAdmin(),"/api/brand/reviews").andExpect(status().isOk()).body()).contains(job,"MEASUREMENT","Нужна запись статистики на момент запроса");
        verifyNoInteractions(api);
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
    }

    @Test
    void simultaneousQuotesHaveOnePendingLeaseAndOneSnapshot() throws Exception {
        String job=pendingPost();
        var args=Map.of("jobId",job,"platform",YT);
        var entered=new CountDownLatch(1);
        var finish=new CountDownLatch(1);
        var external=jdbc.queryForObject("select external_id from social_account where user_id=? and platform=?",String.class,creator.id(),YT);
        reset(api);
        doAnswer(i->{
            entered.countDown();
            assertThat(finish.await(15,TimeUnit.SECONDS)).isTrue();
            return new ScrapeVideo(external,"creator",2600L,null,null,null,null,Instant.now());
        }).when(api).video(any(),anyString());
        try(var pool=Executors.newSingleThreadExecutor()) {
            var first=pool.submit(()->act(creator,"quote",args));
            JsonNode pending;
            try {
                assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
                pending=act(creator,"quote",args);
                assertThat(pending.path("state").asText()).isEqualTo("PENDING");
                assertThat(pending.path("unavailable").asBoolean()).isFalse();
                post(creator,"pay",Map.of("jobId",job,"platform",YT,"quoteId",pending.get("quoteId").asText()))
                    .andExpect(status().isBadRequest());
            } finally { finish.countDown(); }
            var result=first.get(15,TimeUnit.SECONDS);
            assertThat(result.path("state").asText()).isEqualTo("READY");
            assertThat(result.path("quoteId")).isEqualTo(pending.path("quoteId"));
            assertThat(act(creator,"quote",args)).isEqualTo(result);
        }
        verify(api,times(1)).video(any(),anyString());
    }

    @Test
    void changedTrustCapRequiresNewQuoteIdForTheSameMeasurement() {
        String job=pendingPost();
        approve(job,YT);
        var args=Map.of("jobId",job,"platform",YT);
        scrape(4200);
        var initial=act(creator,"quote",args);
        reset(api);
        long old=limits.getNewCreatorMaxPayableViews();
        try {
            limits.setNewCreatorMaxPayableViews(2500);
            assertThat(jdbc.update("update creator_profile set trust_level='RESTRICTED',trust_manual=true where user_id=?",creator.id())).isOne();
            var stale=Map.of("jobId",job,"platform",YT,"quoteId",initial.get("quoteId").asText());
            post(creator,"pay",stale).andExpect(status().isConflict());
            var fresh=act(creator,"quote",args);
            assertThat(fresh.path("amount").asLong()).isEqualTo(750);
            assertThat(fresh.path("quoteId")).isNotEqualTo(initial.path("quoteId"));
            assertThat(fresh.path("capturedAt")).isEqualTo(initial.path("capturedAt"));
            post(creator,"pay",stale).andExpect(status().isBadRequest());
            assertThat(longColumn("select count(*) from application where brand_task_id=?",UUID.fromString(job))).isZero();
            act(creator,"pay",quote(job,YT));
            verifyNoInteractions(api);
        } finally { limits.setNewCreatorMaxPayableViews(old); }
    }

    @Test
    void oldFilesRemainQuarantinedUntilOwnerChecksOriginalTag() {
        connect(creator,YT);
        String video=add();
        UUID id=UUID.fromString(video);
        assertThat(view(owner).at("/characters/0/avatarKeys/0").asText()).contains("/avatars/");
        String oldAvatar="brand/"+campaign+"/"+UUID.randomUUID()+".jpg";
        jdbc.update("update brand_character set avatars=? where id=?",oldAvatar,UUID.fromString(ch));
        assertThat(view(creator).at("/characters/0/avatars").size()).isZero();
        assertThat(view(owner).at("/characters/0/legacyAvatarCount").asInt()).isOne();
        jdbc.update("update brand_video set file_key=upload_key,upload_key=null,preview_key='old-preview' where id=?",id);
        String old=jdbc.queryForObject("select file_key from brand_video where id=?",String.class,id);
        var body=Map.of("videoId",video);
        assertThat(view(creator).at("/characters/0/available").asLong()).isZero();
        assertThat(view(owner).at("/videos/0/needsSeal").asBoolean()).isTrue();
        assertThat(view(owner).at("/videos/0/previewUrl").isNull()).isTrue();
        post(creator,"reserve",choice(video,List.of(YT))).andExpect(status().isBadRequest());
        post(creator,"seal",body).andExpect(status().isBadRequest());
        jdbc.update("update brand_video set fingerprint='different:5000' where id=?",id);
        post(owner,"seal",body).andExpect(status().isBadRequest());
        jdbc.update("update brand_video set fingerprint=? where id=?",old+":5000",id);
        act(owner,"seal",body);
        String secured=jdbc.queryForObject("select legacy_copy from brand_video where id=?",String.class,id);
        assertThat(secured).contains("/originals/").isNotEqualTo(old);
        act(owner,"seal",body);
        assertThat(longColumn("select count(*) from brand_video where id=? and file_key=? and legacy_copy=? and preview_key is null",id,old,secured)).isOne();
        reserve(video,List.of(YT));
        assertThat(view(creator).at("/jobs/0/downloadUrl").asText()).contains(secured).doesNotContain(old);
    }

    @Test
    void storageOutageIsNotReportedAsMissingUpload() {
        String key="brand/"+campaign+"/"+UUID.randomUUID()+".mp4";
        var body=Map.of("title","Условное копирование","characterId",ch,"key",key);
        doThrow(S3Exception.builder().statusCode(503).build(),S3Exception.builder().statusCode(404).build())
                .when(s3).headObject(any(HeadObjectRequest.class));
        assertThat(post(owner,"video",body).andExpect(status().isBadRequest()).body()).contains("Повторите сохранение");
        assertThat(post(owner,"video",body).andExpect(status().isBadRequest()).body()).contains("Повторите загрузку");
    }

    @Test
    void staleMeasurementLeaseBecomesUnavailableAndLateAnswerCannotReplaceIt() throws Exception {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        var args=Map.of("jobId",job,"platform",YT);
        var started=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        String author=jdbc.queryForObject("select external_id from social_account where user_id=? and platform=?",String.class,creator.id(),YT);
        reset(api);
        doAnswer(i->{
            started.countDown();
            assertThat(release.await(15,TimeUnit.SECONDS)).isTrue();
            return new ScrapeVideo(author,"creator",42000L,null,null,null,null,Instant.now());
        }).when(api).video(any(),anyString());
        try(var pool=Executors.newSingleThreadExecutor()) {
            var first=pool.submit(()->post(creator,"quote",args).status());
            try {
                assertThat(started.await(10,TimeUnit.SECONDS)).isTrue();
                var pending=act(creator,"quote",args);
                jdbc.update("update brand_quote set measuring_until=clock_timestamp()-interval '1 second' where task_id=?",id);
                var failed=act(creator,"quote",args);
                assertThat(failed.path("state").asText()).isEqualTo("UNAVAILABLE");
                assertThat(failed.path("capturedAt")).isEqualTo(pending.path("capturedAt"));
                assertThat(failed.path("quoteId")).isEqualTo(pending.path("quoteId"));
                act(creator,"pay",quote(job,YT));
            } finally { release.countDown(); }
            assertThat(first.get(10,TimeUnit.SECONDS)).isEqualTo(400);
        }
        approve(job,YT);
        assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("REVIEW");
        assertThat(longColumn("select count(*) from brand_quote where task_id=? and views is null",id)).isOne();
        verify(api,times(1)).video(any(),anyString());
    }

    @Test
    void secondImportOfIdenticalBytesReturnsActualAssignmentEvenForAnotherProfile() {
        String video=add();
        String other=act(owner,"character",Map.of("name","Другая героиня")).at("/characters/1/id").asText();
        String original=jdbc.queryForObject("select upload_key from brand_video where id=?",String.class,UUID.fromString(video));
        String another="brand/"+campaign+"/"+UUID.randomUUID()+".mp4";
        doReturn(HeadObjectResponse.builder().contentLength(5000L).contentType("video/mp4").eTag(original).build())
                .when(s3).headObject(any(HeadObjectRequest.class));
        for (String key:List.of(another,original)) {
            var receipt=post(owner,"video",Map.of("key",key,"characterId",other,"title","Повтор"))
                    .andExpect(status().isConflict()).json();
            assertThat(receipt.path("code").asText()).isEqualTo("DUPLICATE_VIDEO");
            assertThat(receipt.path("id").asText()).isEqualTo(video);
            assertThat(receipt.path("characterId").asText()).isEqualTo(ch);
            assertThat(receipt.path("allowedPlatforms")).hasSize(3);
        }
        assertThat(longColumn("select count(*) from brand_video where campaign_id=?",campaign)).isOne();
    }

    private JsonNode moderationRow(UUID work) {
        for (var r:getAs(superAdmin(),"/api/admin/moderation/applications").andExpect(status().isOk()).json())
            if (work.toString().equals(r.path("id").asText())) return r;
        throw new AssertionError("Missing application");
    }

    @Test
    void legacyManualPendingHasOneImmutableReplacementAndNoLaterGrowthOrAutoApproval() {
        String job=pendingPost(), path="/api/brand/reviews/{id}";
        UUID id=UUID.fromString(job);
        approve(job,YT);
        doThrow(new ScrapeCreatorsException(503,"timeout")).when(api).video(any(),anyString());
        act(creator,"pay",quote(job,YT));
        var upload=Map.of("jobId",job,"platform",YT,"contentType","video/mp4");
        String original=act(creator,"recording",upload).get("key").asText();
        act(creator,"pay",Map.of("jobId",job,"platform",YT,"claimedViews",3000,"recordingKey",original));
        reset(api);
        var admin=new Actor(superAdmin(),0,"fixture");
        UUID work=jdbc.queryForObject("select application_id from brand_task where id=?",UUID.class,id);
        // Equivalent to the pending V77 row in BrandUpgradeTest. No trusted object for this old key.
        jdbc.update("update application set stats_recording_key='stats-recordings/legacy.mp4' where id=?",work);
        jdbc.update("delete from brand_recording where task_id=?",id);
        String frozen="select id,submitted_at,video_key,billing_snapshot_id,billing_views,stats_recording_key from application where id=?";
        var before=jdbc.queryForMap(frozen,work);
        String at=((java.sql.Timestamp)before.get("submitted_at")).toInstant().toString();
        var row=moderationRow(work);
        assertThat(row.at("/brandPreview/legacyProofRequired").asBoolean()).isTrue();
        assertThat(row.path("statsRecordingUrl").isTextual()).isFalse();
        assertThat(myApplication(creator,work).path("statsRecordingUrl").isTextual()).isFalse();
        assertThat(reviewRow(job,"EVIDENCE").path("reason").asText()).contains("архив");
        moderate(admin,work,"APPROVED",null).andExpect(status().isConflict());
        post(newCreator(),"legacyRecording",upload).andExpect(status().isBadRequest());
        post(owner,"legacyRecording",upload).andExpect(status().isBadRequest());
        post(creator,"recording",upload).andExpect(status().isBadRequest());
        String stale=act(creator,"legacyRecording",upload).get("key").asText();
        String key=act(creator,"legacyRecording",upload).get("key").asText();
        for (String bad:List.of(stale,original,"stats-recordings/legacy.mp4","brand-evidence/another-job.mp4"))
            post(creator,"replaceRecording",Map.of("jobId",job,"platform",YT,"recordingKey",bad)).andExpect(status().isBadRequest());
        post(creator,"replaceRecording",Map.of("jobId",job,"platform",YT,"recordingKey",key,"claimedViews",9999)).andExpect(status().isBadRequest());
        var commit=Map.of("jobId",job,"platform",YT,"recordingKey",key);
        act(creator,"replaceRecording",commit);
        post(creator,"replaceRecording",commit).andExpect(status().isBadRequest());
        var first=moderationRow(work);
        assertThat(first.path("statsRecordingUrl").asText()).doesNotContain("legacy.mp4").isNotBlank();
        var evidence=new HashMap<String,Object>();
        evidence.put("proofVersion",first.at("/brandPreview/proofVersion").asText());
        evidence.put("platform",YT);
        evidence.put("decision","INSUFFICIENT_PROOF");
        evidence.put("videoKey",before.get("video_key"));
        evidence.put("reason","На экране видны только минуты. Нужна архивная статистика с секундами");
        postAs(admin.token(),evidence,path,job).andExpect(status().isOk());
        postAs(admin.token(),evidence,path,job).andExpect(status().isBadRequest());
        assertThat(reviewRow(job,"EVIDENCE").path("proofIssue").asText()).contains("минуты");
        assertThat(view(creator).at("/jobs/0/legacyProofRequired").asBoolean()).isTrue();
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        moderate(admin,work,"APPROVED",null).andExpect(status().isConflict());
        String next=act(creator,"legacyRecording",upload).path("key").asText();
        var task=act(creator,"replaceRecording",Map.of("jobId",job,"platform",YT,"recordingKey",next)).at("/jobs/0");
        assertThat(task.path("legacyProofRequired").asBoolean()).isFalse();
        assertThat(task.path("proofIssue").isTextual()).isFalse();
        evidence.put("decision","CONFIRM_PROOF");
        evidence.put("reason","Сверены архивный источник, дата и ID");
        evidence.put("observedViews",3000);
        evidence.put("observedAt",at);
        postAs(admin.token(),evidence,path,job).andExpect(status().isBadRequest());
        evidence.put("proofVersion",moderationRow(work).at("/brandPreview/proofVersion").asText());
        postAs(admin.token(),evidence,path,job).andExpect(status().isBadRequest());
        evidence.put("originalSource",true);
        evidence.put("observedAt",Instant.parse(at).plusSeconds(1).toString());
        postAs(admin.token(),evidence,path,job).andExpect(status().isBadRequest());
        evidence.put("observedAt",at);
        evidence.put("observedViews",3001);
        postAs(admin.token(),evidence,path,job).andExpect(status().isBadRequest());
        evidence.put("observedViews",3000);
        postAs(admin.token(),evidence,path,job).andExpect(status().isOk());
        postAs(admin.token(),evidence,path,job).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForMap(frozen,work)).isEqualTo(before);
        assertThat(longColumn("select count(*) from application where brand_task_id=? and status='PENDING' and accrued_kopecks=0",id)).isOne();
        assertThat(longColumn("select count(*) from application_view_snapshot where application_id=?",work)).isOne();
        moderate(admin,work,"APPROVED",null).andExpect(status().isOk());
        assertThat(longColumn("select count(*) from application where brand_task_id=? and status='APPROVED'",id)).isOne();
        assertThat(longColumn("select count(*) from brand_proof_check where application_id=?",work)).isOne();
        assertThat(jdbc.queryForMap(frozen,work)).isEqualTo(before);
        assertThat(longColumn("select count(*) from brand_review_event where task_id=? and proof_version is not null and archived_source_verified",id)).isOne();
        post(creator,"legacyRecording",upload).andExpect(status().isBadRequest());
        verifyNoInteractions(api);
    }

    private String unavailableAtDeadline() {
        String job=pendingPost();
        jdbc.update("update brand_task set min_views=2000 where id=?",UUID.fromString(job));
        doThrow(new ScrapeCreatorsException(503,"timeout")).when(api).video(any(),anyString());
        act(creator,"pay",quote(job,YT));
        reset(api);
        advanceBeyondWindow(UUID.fromString(job));
        approve(job,YT);
        assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("REVIEW");
        return job;
    }

    private Map<String,Object> manualDecision(String job,String code) {
        var item=reviewRow(job,"ELIGIBILITY");
        assertThat(item.get("eligibilityHold").asText()).isEqualTo(code);
        assertThat(item.path("manualProofUrl").asText()).isNotBlank();
        assertThat(item.path("views").isNumber()).isFalse();
        return new HashMap<>(Map.of("videoKey",item.get("videoKey").asText(),"platform",YT,"decision","REASSESS",
                "reason","Проверены условия и своевременный архив","eligibilityHold",code,
                "reviewId",item.get("reviewId").asLong(),"proofVersion",item.get("proofVersion").asText(),
                "quoteId",item.get("quoteId").asText()));
    }

    private Map<String,Object> manualUpload(String job,long views) {
        var upload=Map.of("jobId",job,"platform",YT,"contentType","video/mp4");
        String key=act(creator,"recording",upload).path("key").asText();
        return new HashMap<>(Map.of("jobId",job,"platform",YT,"recordingKey",key,"claimedViews",views));
    }

    @Test
    void manualClaimBlockedUntilIndependentReassessmentPreservesOriginalEvidence() {
        String job=unavailableAtDeadline(), path="/api/brand/reviews/{id}";
        var id=UUID.fromString(job);
        var item=reviewRow(job,"MEASUREMENT");
        var ask=Map.of("platform",YT,"videoKey",item.get("videoKey").asText(),"decision","REQUEST_PROOF","reason","Архив на момент запроса");
        postAs(superAdmin(),ask,path,id).andExpect(status().isOk());
        assertThat(postAs(superAdmin(),ask,path,id).andExpect(status().isOk()).json().path("replayed").asBoolean()).isTrue();
        assertThat(longColumn("select count(*) from brand_review_event where task_id=? and outcome='REQUEST_PROOF'",id)).isOne();
        var claim=manualUpload(job,3000);
        jdbc.update("update creator_profile set trust_level='BLOCKED',trust_manual=true where user_id=?",creator.id());
        var held=act(creator,"pay",claim).at("/jobs/0");
        assertThat(held.path("claimedViews").asLong()).isEqualTo(3000);
        assertThat(held.path("views").isNumber()).isFalse();
        assertThat(held.path("capturedAt")).isEqualTo(item.path("capturedAt"));
        var a=manualDecision(job,"BLOCKED");
        post(creator,"pay",claim).andExpect(status().isBadRequest());
        postAs(owner.token(),a,path,id).andExpect(status().isBadRequest());
        assertThat(postAs(superAdmin(),a,path,id).andExpect(status().isOk()).json().path("outcome").asText()).isEqualTo("HELD");
        postAs(superAdmin(),a,path,id).andExpect(status().isConflict());
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        a=manualDecision(job,"BLOCKED");
        jdbc.update("update creator_profile set trust_level='TRUSTED' where user_id=?",creator.id());
        assertThat(postAs(superAdmin(),a,path,id).andExpect(status().isOk()).json().path("outcome").asText()).isEqualTo("RESTORED");
        var work=jdbc.queryForObject("select application_id from brand_task where id=?",UUID.class,id);
        assertThat(longColumn("""
                select count(*) from application a join application_view_snapshot m on m.id=a.billing_snapshot_id
                where a.id=? and a.status='PENDING' and m.source='MANUAL' and m.captured_at=?
                    and a.accrued_kopecks=0 and m.views=3000 and a.stats_recording_key is not null
                """,work,java.sql.Timestamp.from(Instant.parse(item.get("capturedAt").asText())))).isOne();
        moderate(new Actor(superAdmin(),0,"fixture"),work,"APPROVED",null).andExpect(status().isConflict());
        assertThat(moderationRow(work).at("/brandPreview/proofVersion").asText()).isEqualTo(a.get("proofVersion"));
        verifyNoInteractions(api);
    }

    @Test
    void manualBelowMinimumRequiresSameSnapshotForCorrectionAndVerifiedDecline() {
        String job=unavailableAtDeadline(),path="/api/brand/reviews/{id}";
        UUID id=UUID.fromString(job);
        // Legacy timely reviews do not necessarily have a V78 quote.
        jdbc.update("delete from brand_quote where task_id=?",id);
        var staleIntent=manualUpload(job,1999);
        var held=act(creator,"pay",manualUpload(job,1999)).at("/jobs/0");
        String captured=held.path("capturedAt").asText();
        var a=manualDecision(job,"BELOW_MIN");
        a.put("decision","DECLINE_ELIGIBILITY");
        a.put("confirmed",true);
        postAs(superAdmin(),a,path,id).andExpect(status().isBadRequest());
        a.put("decision","RETURN_PROOF");
        postAs(superAdmin(),a,path,id).andExpect(status().isOk());
        var restored=view(creator).at("/jobs/0");
        assertThat(restored.path("capturedAt").asText()).isEqualTo(captured);
        assertThat(restored.path("claimedViews").asLong()).isEqualTo(1999);
        post(creator,"pay",staleIntent).andExpect(status().isBadRequest());
        var next=manualUpload(job,5000);
        post(creator,"pay",next).andExpect(status().isBadRequest());
        next.put("claimedViews",1999);
        act(creator,"pay",next);
        var b=manualDecision(job,"BELOW_MIN");
        assertThat(b.get("proofVersion")).isNotEqualTo(a.get("proofVersion"));
        b.put("decision","DECLINE_ELIGIBILITY");
        b.put("confirmed",true);
        b.put("observedAt",captured);
        b.put("observedViews",1999);
        postAs(superAdmin(),b,path,id).andExpect(status().isBadRequest());
        b.put("originalSource",true);
        b.put("observedAt",Instant.parse(captured).plusSeconds(1).toString());
        postAs(superAdmin(),b,path,id).andExpect(status().isBadRequest());
        b.put("observedAt",captured);
        b.put("observedViews",2000);
        postAs(superAdmin(),b,path,id).andExpect(status().isBadRequest());
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        b.put("observedViews",1999);
        postAs(superAdmin(),b,path,id).andExpect(status().isOk());
        postAs(superAdmin(),b,path,id).andExpect(status().isConflict());
        assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("REJECTED");
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        assertThat(longColumn("select count(*) from brand_review_event where task_id=? and outcome='DECLINE_ELIGIBILITY' and archived_source_verified",id)).isOne();
        verifyNoInteractions(api);
    }

    @Test
    void closedOfferAfterDisconnectKeepsMatchUntilSameOwnerReconnectsAndReconfirms() {
        String job=pendingPost(), path="/api/brand/reviews/{id}";
        UUID id=UUID.fromString(job);
        scrape(4200);
        act(creator,"pay",quote(job,YT));
        reset(api);
        advanceBeyondWindow(id);
        var frozen=jdbc.queryForMap("select views,captured_at,selected_platform from brand_task where id=?",id);
        String external=jdbc.queryForObject("select external_id from social_account where user_id=? and platform=?",String.class,creator.id(),YT);
        jdbc.update("delete from social_account where user_id=? and platform=?",creator.id(),YT);
        jdbc.update("update campaign set status='COMPLETED' where id=?",campaign);
        approve(job,YT);
        assignments.expire();
        var jobRow=view(creator).at("/jobs/0");
        assertThat(jobRow.at("/links/0/verified").asBoolean()).isTrue();
        assertThat(jobRow.path("reconnectRequired").asBoolean()).isTrue();
        assertThat(jobRow.path("eligibilityHold").asText()).isEqualTo("OWNERSHIP");
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isOne();
        var a=assess(job,"OWNERSHIP");
        a.put("decision","DECLINE_ELIGIBILITY");
        a.put("confirmed",true);
        postAs(superAdmin(),a,path,id).andExpect(status().isBadRequest());
        var sameId=UUID.randomUUID();
        var other=newCreator();
        var reconnect=Map.of("jobId",job,"platform",YT);
        jdbc.update("""
                insert into social_account(id,user_id,platform,external_id,status,link_method)
                values(?,?,?,?,'ACTIVE','SCRAPE')
                """,sameId,other.id(),YT,external);
        post(creator,"reconnect",reconnect).andExpect(status().isBadRequest());
        post(other,"reconnect",reconnect).andExpect(status().isBadRequest());
        jdbc.update("update social_account set user_id=?,external_id='wrong-id' where id=?",creator.id(),sameId);
        post(creator,"reconnect",reconnect).andExpect(status().isBadRequest());
        jdbc.update("update social_account set external_id=? where id=?",external,sameId);
        post(creator,"bind",Map.of("characterId",ch,"accountId",sameId)).andExpect(status().isBadRequest());
        act(creator,"reconnect",reconnect);
        var linked=act(creator,"reconnect",reconnect).at("/jobs/0");
        assertThat(linked.path("reconnectRequired").asBoolean()).isFalse();
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        a=assess(job,"OWNERSHIP");
        assertThat(postAs(superAdmin(),a,path,id).andExpect(status().isOk()).json().path("outcome").asText()).isEqualTo("RESTORED");
        assertThat(jdbc.queryForMap("select views,captured_at,selected_platform from brand_task where id=?",id)).isEqualTo(frozen);
        var q=view(creator).at("/jobs/0/revised");
        act(creator,"reconfirm",Map.of("jobId",job,"platform",YT,"quoteId",q.get("quoteId").asText()));
        UUID work=jdbc.queryForObject("select application_id from brand_task where id=?",UUID.class,id);
        jdbc.update("update social_account set status='REVOKED' where id=?",sameId);
        var reviewer=new Actor(superAdmin(),0,"fixture");
        moderate(reviewer,work,"APPROVED",null).andExpect(status().isConflict());
        assertThat(longColumn("select count(*) from application where brand_task_id=? and status='PENDING' and accrued_kopecks=0",id)).isOne();
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        verifyNoInteractions(api);
    }

    @Test
    void statisticsServerBoundaryUsesBinaryMegabytesAndValidatesBeforeFreezing() {
        String job=unavailableAtDeadline();
        var claim=manualUpload(job,3000);
        long max=500L*1024*1024;
        for (long size:List.of(0L,max+1)) {
            doReturn(HeadObjectResponse.builder().contentLength(size).contentType("video/mp4").eTag("archive").build())
                    .when(s3).headObject(any(HeadObjectRequest.class));
            post(creator,"pay",claim).andExpect(status().isBadRequest());
            assertThat(longColumn("select count(*) from brand_recording where task_id=? and frozen_key is not null",UUID.fromString(job))).isZero();
        }
        doReturn(HeadObjectResponse.builder().contentLength(max).contentType("video/mp4").eTag("archive").build())
                .when(s3).headObject(any(HeadObjectRequest.class));
        assertThat(act(creator,"pay",claim).at("/jobs/0/status").asText()).isEqualTo("SUBMITTED");
        assertThat(longColumn("select count(*) from application where brand_task_id=? and accrued_kopecks=0",UUID.fromString(job))).isOne();
        verifyNoInteractions(api);
    }

    private JsonNode reviewRow(String job,String kind) {
        for (var r:getAs(superAdmin(),"/api/brand/reviews").andExpect(status().isOk()).json())
            if (job.equals(r.path("id").asText()) && kind.equals(r.path("kind").asText())) return r;
        throw new AssertionError("Missing "+kind);
    }

    private Map<String,Object> assess(String job,String issue) {
        var r=reviewRow(job,"ELIGIBILITY");
        assertThat(r.path("eligibilityHold").asText()).isEqualTo(issue);
        assertThat(r.path("views").asLong()).isEqualTo(4200);
        return new HashMap<>(Map.of("platform",YT,"decision","REASSESS","videoKey",r.path("videoKey").asText(),
                "quoteId",r.path("quoteId").asText(),"eligibilityHold",issue,"reviewId",r.path("reviewId").asLong(),
                "reason","Вручную сверили действующие ограничения"));
    }

    @Test
    void blockedAtMatchKeepsReserveAndArchivedSnapshotUntilExplicitReconfirmation() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        scrape(4200);
        act(creator,"pay",quote(job,YT));
        reset(api);
        advanceBeyondWindow(id);
        jdbc.update("update creator_profile set trust_level='BLOCKED',trust_manual=true where user_id=?",creator.id());
        approve(job,YT);
        assignments.expire();
        var held=view(creator).at("/jobs/0");
        assertThat(held.path("status").asText()).isEqualTo("REVIEW");
        assertThat(held.path("awaitingMatch").asBoolean()).isFalse();
        assertThat(held.at("/links/0/verified").asBoolean()).isTrue();
        assertThat(held.path("eligibilityHold").asText()).isEqualTo("BLOCKED");
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isOne();
        post(creator,"recording",Map.of("jobId",job,"platform",YT,"contentType","video/mp4")).andExpect(status().isBadRequest());
        post(creator,"pay",Map.of("jobId",job,"platform",YT,"claimedViews",9999)).andExpect(status().isBadRequest());
        String path="/api/brand/reviews/{id}";
        var a=assess(job,"BLOCKED");
        postAs(owner.token(),a,path,job).andExpect(status().isBadRequest());
        assertThat(postAs(superAdmin(),a,path,job).andExpect(status().isOk()).json().path("outcome").asText()).isEqualTo("HELD");
        postAs(superAdmin(),a,path,job).andExpect(status().isConflict());
        a=assess(job,"BLOCKED");
        jdbc.update("update creator_profile set trust_level='TRUSTED' where user_id=?",creator.id());
        var refuse=new HashMap<>(a);
        refuse.put("confirmed",true);
        refuse.put("decision","DECLINE_ELIGIBILITY");
        postAs(superAdmin(),refuse,path,job).andExpect(status().isBadRequest());
        assertThat(postAs(superAdmin(),a,path,job).andExpect(status().isOk()).json().path("outcome").asText()).isEqualTo("RESTORED");
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        var q=view(creator).at("/jobs/0/revised");
        var choice=Map.of("jobId",job,"platform",YT,"quoteId",q.path("quoteId").asText());
        act(creator,"reconfirm",choice);
        post(creator,"reconfirm",choice).andExpect(status().isBadRequest());
        assertThat(longColumn("""
                select count(*) from application a join application_view_snapshot m on a.billing_snapshot_id=m.id
                where a.brand_task_id=? and m.views=4200 and m.captured_at=? and a.status='PENDING'
                """,id,java.sql.Timestamp.from(Instant.parse(held.get("capturedAt").asText())))).isOne();
        verifyNoInteractions(api);
    }

    @Test
    void capBelowFrozenMinimumAtMatchAndReconfirmRequiresIndependentDecision() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        jdbc.update("update brand_task set min_views=2000 where id=?",id);
        scrape(4200);
        act(creator,"pay",quote(job,YT));
        reset(api);
        advanceBeyondWindow(id);
        long old=limits.getNewCreatorMaxPayableViews();
        try {
            limits.setNewCreatorMaxPayableViews(1000);
            jdbc.update("update creator_profile set trust_level='RESTRICTED',trust_manual=true where user_id=?",creator.id());
            approve(job,YT);
            var a=assess(job,"BELOW_MIN");
            String path="/api/brand/reviews/{id}";
            limits.setNewCreatorMaxPayableViews(2500);
            postAs(superAdmin(),a,path,job).andExpect(status().isOk());
            var q=view(creator).at("/jobs/0/revised");
            assertThat(q.path("amount").asLong()).isEqualTo(750);
            limits.setNewCreatorMaxPayableViews(1999);
            var held=act(creator,"reconfirm",Map.of("jobId",job,"platform",YT,"quoteId",q.get("quoteId").asText()));
            assertThat(held.at("/jobs/0/eligibilityHold").asText()).isEqualTo("BELOW_MIN");
            a=assess(job,"BELOW_MIN");
            a.put("decision","DECLINE_ELIGIBILITY");
            postAs(superAdmin(),a,path,job).andExpect(status().isBadRequest());
            assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
            a.put("confirmed",true);
            postAs(superAdmin(),a,path,job).andExpect(status().isOk());
            postAs(superAdmin(),a,path,job).andExpect(status().isConflict());
            assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("REJECTED");
            assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isOne();
            assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
            assertThat(longColumn("select count(*) from brand_review_event where task_id=? and outcome='DECLINE_ELIGIBILITY'",id)).isOne();
            verifyNoInteractions(api);
        } finally { limits.setNewCreatorMaxPayableViews(old); }
    }

    @Test
    void capChangeDuringDelayedMatchRequiresExplicitReconfirmationOfOnlyOriginalSnapshot() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        scrape(4200);
        var initial=quote(job,YT);
        act(creator,"pay",initial);
        reset(api);
        advanceBeyondWindow(id);
        long old=limits.getNewCreatorMaxPayableViews();
        try {
            limits.setNewCreatorMaxPayableViews(2500);
            jdbc.update("update creator_profile set trust_level='RESTRICTED',trust_manual=true where user_id=?",creator.id());
            approve(job,YT);
            assignments.expire();
            var task=view(creator).at("/jobs/0");
            assertThat(task.at("/revised/amount").asLong()).isEqualTo(750);
            assertThat(task.get("views").asLong()).isEqualTo(4200);
            assertThat(task.get("status").asText()).isEqualTo("PUBLISHED");
            assertThat(view(creator).path("pending").asInt()).isZero();
            assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
            assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
            post(creator,"quote",initial).andExpect(status().isBadRequest());
            post(creator,"pay",initial).andExpect(status().isBadRequest());
            post(creator,"reconfirm",initial).andExpect(status().isConflict());
            var second=Map.of("jobId",job,"platform",YT,"quoteId",task.at("/revised/quoteId").asText());
            limits.setNewCreatorMaxPayableViews(2200);
            post(creator,"reconfirm",second).andExpect(status().isConflict());
            var revised=view(creator).at("/jobs/0/revised");
            assertThat(revised.get("amount").asLong()).isEqualTo(660);
            assertThat(revised.get("quoteId")).isNotEqualTo(task.at("/revised/quoteId"));
            var finalChoice=Map.of("jobId",job,"platform",YT,"quoteId",revised.get("quoteId").asText());
            post(newCreator(),"reconfirm",finalChoice).andExpect(status().isBadRequest());
            var submitted=act(creator,"reconfirm",finalChoice).at("/jobs/0");
            assertThat(submitted.path("status").asText()).isEqualTo("SUBMITTED");
            assertThat(submitted.path("capturedAt")).isEqualTo(task.get("capturedAt"));
            post(creator,"reconfirm",finalChoice).andExpect(status().isBadRequest());
            assertThat(longColumn("""
                    select count(*) from application a join brand_quote q on a.brand_task_id=q.task_id
                    where a.brand_task_id=? and a.views=4200 and a.billing_views=2200
                        and a.submitted_at=q.captured_at and a.status='PENDING' and not q.reconfirm_amount
                    """,id)).isOne();
            verifyNoInteractions(api);
        } finally { limits.setNewCreatorMaxPayableViews(old); }
    }

    private void race(Callable<Integer> one,Callable<Integer> two) throws Exception {
        var gate=new CyclicBarrier(2);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{ gate.await(10,TimeUnit.SECONDS); return one.call(); });
            var b=pool.submit(()->{ gate.await(10,TimeUnit.SECONDS); return two.call(); });
            assertThat(List.of(a.get(25,TimeUnit.SECONDS),b.get(25,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200,400);
        }
    }

    @Test
    void globalLimitAcrossCampaignsIncludesUncertainExpiredJobs() throws Exception {
        connect(creator,TT);
        reserve(add(),List.of(TT));
        reserve(add(),List.of(TT));
        UUID first=campaign;
        campaign=launchCampaign(owner,Map.of("brandAccounts",true));
        ch=act(owner,"character",Map.of("name","Второй бренд")).at("/characters/0/id").asText();
        connect(creator,YT);
        String x=add(),y=add();
        race(()->post(creator,"reserve",choice(x,List.of(YT))).status(),
                ()->post(creator,"reserve",choice(y,List.of(YT))).status());
        when(profiles.confirmedAbsent(any())).thenReturn(false);
        jdbc.update("update brand_task set expires_at=now()-interval '10 minutes' where creator_id=?",creator.id());
        assignments.expire();
        for (int i=0;i<4;i++) {
            jdbc.update("update brand_task set inspect_after=now()-interval '1 minute' where creator_id=?",creator.id());
            assignments.expire();
        }
        assertThat(longColumn("select sum(inspection_attempts) from brand_task where creator_id=?",creator.id())).isEqualTo(9);
        assertThat(view(creator).path("pending").asInt()).isEqualTo(3);
        assertThat(longColumn("select count(*) from brand_penalty where creator_id=?",creator.id())).isZero();
        post(creator,"reserve",choice(add(),List.of(YT))).andExpect(status().isBadRequest());
        campaign=first;
        assertThat(view(creator).path("pending").asInt()).isEqualTo(3);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(4100);
    }

    @Test
    void onlyOneCreatorWinsTheLastSlot() throws Exception {
        String video=add();
        List<Actor> authors=List.of(newCreator(),newCreator(),creator,newCreator());
        authors.forEach(author->connect(author,TT));
        var request=choice(video,List.of(TT));
        act(authors.get(0),"reserve",request);
        act(authors.get(1),"reserve",request);
        race(()->post(authors.get(2),"reserve",request).status(),()->post(authors.get(3),"reserve",request).status());
        assertThat(longColumn("select count(*) from brand_slot where video_id=?",UUID.fromString(video))).isEqualTo(3);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(6300);
    }

    @Test
    void onlyOneConfirmedQuoteWinsAndNeverRefetches() throws Exception {
        connect(creator,YT);
        connect(creator,IG);
        String job=reserve(add(),List.of(YT,IG));
        scrape(5000);
        act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
        act(creator,"publish",Map.of("jobId",job,"platform",IG,"url","https://www.instagram.com/reel/k"+creator.id()+"/"));
        approve(job,YT);
        approve(job,IG);
        var a=quote(job,YT);
        var b=quote(job,IG);
        assertThat(quote(job,YT)).isEqualTo(a);
        reset(api);
        race(()->post(creator,"pay",a).status(),()->post(creator,"pay",b).status());
        verifyNoInteractions(api);
        assertThat(longColumn("select count(*) from application where brand_task_id=?",UUID.fromString(job))).isEqualTo(1);
    }

    @Test
    void ownerRoleIsCheckedAfterLoginAndCreateReplayKeepsOriginalId() {
        var body=Map.of("requestId",UUID.randomUUID().toString(),"name","Один профиль");
        var first=act(owner,"character",body);
        var second=act(owner,"character",Map.of("requestId",body.get("requestId"),"name","Переименован"));
        assertThat(first.path("characters").size()).isEqualTo(2);
        assertThat(first.at("/characters/1/id")).isEqualTo(second.at("/characters/1/id"));
        assertThat(second.path("characters").size()).isEqualTo(2);
        post(newCustomer(),"character",body).andExpect(status().isBadRequest());
        jdbc.update("update users set role='CREATOR' where id=?",owner.id());
        assertThat(post(owner,"character",body).status()).isIn(400,401,403);
        assertThat(postAs(login(owner.email()),body,"/api/brand/{id}/character",campaign).status()).isIn(400,401,403);
        assertThat(longColumn("select count(*) from brand_character where campaign_id=?",campaign)).isEqualTo(2);
    }

    @Test
    void unknownAdditionalSlotStaysHeldUntilSourceConfirmsAbsence() {
        connect(creator,TT);
        connect(creator,YT);
        String job=reserve(add(),List.of(TT,YT));
        UUID id=UUID.fromString(job);
        scrape(4000);
        act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
        approve(job,YT);
        when(profiles.confirmedAbsent(id)).thenReturn(false);
        jdbc.update("update brand_task set expires_at=now()-interval '1 minute' where id=?",id);
        assignments.expire();
        assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isEqualTo(2);
        var body=Map.of("platform",TT,"decision","RECHECK","reason","Контроль источника");
        postAs(owner.token(),body,"/api/brand/reviews/{id}",id).andExpect(status().isBadRequest());
        postAs(superAdmin(),body,"/api/brand/reviews/{id}",id).andExpect(status().isOk());
        assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isEqualTo(2);
        when(profiles.confirmedAbsent(id)).thenReturn(true);
        var replay=postAs(superAdmin(),body,"/api/brand/reviews/{id}",id).andExpect(status().isOk()).json();
        assertThat(replay.path("replayed").asBoolean()).isTrue();
        var again=new HashMap<String,Object>(body);
        again.put("reviewId",reviewRow(job,"ABSENCE").get("reviewId").asLong());
        postAs(superAdmin(),again,"/api/brand/reviews/{id}",id).andExpect(status().isOk());
        assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isEqualTo(1);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
    }

    @Test
    void oldBindingAndPostCannotBeReusedAndStatsUsePublishedAt() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        var pub=Map.of("jobId",job,"platform",YT,"url",shortsUrl());
        when(api.video(any(),anyString())).thenReturn(new ScrapeVideo(null,"creator"+creator.id(),1000L,
                null,null,null,null,Instant.now().minusMillis(50)));
        post(creator,"publish",pub).andExpect(status().isBadRequest());
        assertThat(view(creator).path("pending").asInt()).isEqualTo(1);
        scrape(5000);
        act(creator,"publish",pub);
        assertThat(view(owner).at("/stats/0/posts").asInt()).isZero();
        assertThat(view(owner).at("/stats/0/views").isNull()).isTrue();
        assertThat(act(creator,"quote",pub).path("state").asText()).isEqualTo("READY");
        assertThat(view(creator).path("pending").asInt()).isEqualTo(1);
        approve(job,YT);
        jdbc.update("update brand_task set created_at=now()-interval '8 days' where id=?",UUID.fromString(job));
        jdbc.update("update brand_post set views=null where task_id=?",UUID.fromString(job));
        var stats=act(owner,"stats",Map.of("days",7)).at("/stats/0");
        assertThat(stats.path("posts").asInt()).isEqualTo(1);
        assertThat(stats.path("views").isNull()).isTrue();
        assertThat(stats.path("average").isNull()).isTrue();
        act(creator,"archive",Map.of("profileId",view(creator).at("/profiles/0/id").asText()));
        var other=act(owner,"character",Map.of("name","Другой профиль")).at("/characters/1/id").asText();
        post(creator,"bind",Map.of("characterId",other,"accountId",view(creator).at("/accounts/0/id").asText()))
                .andExpect(status().isBadRequest());
        assertThat(view(creator).at("/jobs/0/links/0/verified").asBoolean()).isTrue();
        assertThat(view(creator).at("/stats").isEmpty()).isTrue();
    }

    @Test
    void intentCannotBeUsedByAnotherCreatorOrJobOrAfterExpiry() {
        String foreign=null;
        for (int i=0;i<2;i++) {
            creator=newCreator();
            connect(creator,YT);
            String job=reserve(add(),List.of(YT));
            scrape(8000);
            act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
            approve(job,YT);
            jdbc.update("update brand_post set published_at=now()-interval '167 hours 59 minutes' where task_id=?",UUID.fromString(job));
            doThrow(new ScrapeCreatorsException(503,"timeout")).when(api).video(any(),anyString());
            var q=quote(job,YT);
            act(creator,"pay",q);
            assertThat(getAs(superAdmin(),"/api/brand/reviews").andExpect(status().isOk()).body()).contains(job);
            String key=act(creator,"recording",Map.of("jobId",job,"platform",YT,"contentType","video/mp4")).get("key").asText();
            if (i==0) foreign=key;
            else {
                post(creator,"pay",Map.of("jobId",job,"platform",YT,"claimedViews",3000,"recordingKey",foreign))
                        .andExpect(status().isBadRequest());
                jdbc.update("update brand_recording set expires_at=now() where upload_key=?",key);
                post(creator,"pay",Map.of("jobId",job,"platform",YT,"claimedViews",3000,"recordingKey",key))
                        .andExpect(status().isBadRequest());
                assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("REVIEW");
            }
        }
    }

    @Test
    void immutableMediaAndBoundedPreviewRetry() {
        String video=add();
        var row=jdbc.queryForMap("select file_key,upload_key from brand_video where id=?",UUID.fromString(video));
        assertThat(row.get("file_key")).isNotEqualTo(row.get("upload_key"));
        assertThat((String)row.get("file_key")).contains("/originals/");
        verify(s3).copyObject(argThat((CopyObjectRequest r)->r.copySourceIfMatch().equals(row.get("upload_key"))));
        jdbc.update("update brand_video set preview_attempts=3,preview_due=now()-interval '5 minutes' where id=?",UUID.fromString(video));
        assertThat(view(owner).at("/videos/0/previewStatus").asText()).isEqualTo("FAILED");
        post(creator,"retryPreview",Map.of("videoId",video)).andExpect(status().isBadRequest());
        act(owner,"retryPreview",Map.of("videoId",video));
        jdbc.update("update brand_video set preview_attempts=3,preview_due=now()-interval '5 minutes' where id=?",UUID.fromString(video));
        post(owner,"retryPreview",Map.of("videoId",video)).andExpect(status().isBadRequest());
    }

    @Test
    void failedQuoteSurvivesDeadlineWithoutLateViews() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        UUID id=UUID.fromString(job);
        scrape(2500);
        act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
        approve(job,YT);
        jdbc.update("update brand_post set published_at=now()-interval '167 hours 59 minutes' where task_id=?",id);
        jdbc.update("update brand_task set expires_at=now()-interval '6 days' where id=?",id);
        doThrow(new ScrapeCreatorsException(503,"timeout")).when(api).video(any(),anyString());
        var q=quote(job,YT);
        jdbc.update("update brand_post set published_at=now()-interval '168 hours' where task_id=?",id);
        assignments.expire();
        reset(api);
        assertThat(act(creator,"pay",q).at("/jobs/0/status").asText()).isEqualTo("REVIEW");
        assignments.expire();
        verifyNoInteractions(api);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        assertThat(longColumn("select count(*) from brand_task t join brand_quote q on t.id=q.task_id where t.id=? and t.captured_at=q.captured_at",id)).isEqualTo(1);
    }

    @Test
    void oldTermsAndSourceCopySurviveChangesAndToggle() {
        connect(creator,YT);
        String video=add();
        String job=reserve(video,List.of(YT));
        act(owner,"settings",Map.of("cap",5000,"goal",1,"bonus",400,"delay",36));
        act(owner,"character",Map.of("id",ch,"instructions","Новые правила","rate",500));
        act(owner,"toggle",Map.of("videoId",video,"enabled",false));
        var previous=view(creator).at("/jobs/0");
        assertThat(previous.path("id").asText()).isEqualTo(job);
        assertThat(previous.path("delay").asInt()).isZero();
        assertThat(previous.path("bonus").asInt()).isEqualTo(100);
        assertThat(previous.path("goal").asInt()).isEqualTo(3);
        assertThat(previous.path("instructions").asText()).isEqualTo("Правила");
        assertThat(previous.path("rate").asInt()).isEqualTo(300);
        assertThat(previous.path("cap").asInt()).isEqualTo(2000);
        assertThat(previous.path("downloadUrl").asText()).contains("/originals/");
        reserve(add(),List.of(YT));
        var next=view(creator).at("/jobs/0");
        assertThat(next.path("rate").asInt()).isEqualTo(500);
        assertThat(next.path("delay").asInt()).isEqualTo(36);
        assertThat(next.path("bonus").asInt()).isEqualTo(100);
    }

    @Test
    void failedConditionalCopyAndRetryDoNotRegisterAnyBrokenOriginal() {
        String key=act(owner,"upload",Map.of("contentType","video/mp4","filename","intro.mp4")).get("key").asText();
        var body=Map.of("title","Реклама · синтетический профиль","characterId",ch,"key",key);
        doThrow(S3Exception.builder().statusCode(412).build()).when(s3).copyObject(any(CopyObjectRequest.class));
        post(owner,"video",body).andExpect(status().isBadRequest());
        assertThat(view(owner).get("videos").size()).isZero();
        assertThat(view(creator).at("/characters/0/available").asInt()).isZero();
    }

    @Test
    void manualMismatchAndUnknownKeepMoneyAndPendingSlot() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        UUID id=UUID.fromString(job);
        scrape(5000);
        var pub=Map.of("jobId",job,"platform",YT,"url",shortsUrl());
        act(creator,"publish",pub);
        String key=jdbc.queryForObject("select video_key from brand_post where task_id=?",String.class,id);
        var q=quote(job,YT);
        act(creator,"pay",q);
        assertThat(view(creator).at("/jobs/0/awaitingMatch").asBoolean()).isTrue();
        var decision=Map.of("platform",YT,"decision","MISMATCH","videoKey",key,"reason","Не тот рекламный ролик");
        postAs(owner.token(),decision,"/api/brand/reviews/{id}",id).andExpect(status().isBadRequest());
        postAs(superAdmin(),decision,"/api/brand/reviews/{id}",id).andExpect(status().isOk());
        postAs(superAdmin(),decision,"/api/brand/reviews/{id}",id).andExpect(status().isBadRequest());
        assertThat(view(creator).at("/jobs/0/reviewReason").asText()).contains("Не тот");
        assertThat(view(creator).at("/jobs/0/awaitingMatch").asBoolean()).isFalse();
        post(creator,"pay",q).andExpect(status().isBadRequest());
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        assertThat(longColumn("select count(*) from brand_quote where task_id=?",id)).isZero();
        assertThat(view(creator).path("pending").asInt()).isEqualTo(1);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
        assertThat(longColumn("select count(*) from brand_review_event where task_id=? and outcome='MISMATCH'",id)).isEqualTo(1);
    }

    /** Synthetic transport only. Click the real inline markup, keeping the application and database shared with MockMvc. */
    @Test
    void websiteAndStudioBotShareOneIdentityLimitReservationAndSubmittedQuote() {
        connect(creator,YT);
        reserve(add(),List.of(YT));
        reserve(add(),List.of(YT));
        String x=add(), y=add();
        var initial=view(creator);
        String title=initial.path("title").asText();
        String expires=java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm")
                .withZone(ZoneId.of("Europe/Moscow")).format(Instant.parse(initial.at("/jobs/0/expiresAt").asText()));
        long chat=8_000_000_000L+creator.id();
        jdbc.update("""
                insert into studio_profile(user_id,telegram_id,telegram_linked_at) values(?,?,now())
                on conflict(user_id) do update set telegram_id=excluded.telegram_id,telegram_linked_at=now()
                """,creator.id(),chat);
        var sender=Map.of("id",chat);
        var origin=Map.of("id",chat,"type","private");

        class PrivateChat {
            JsonNode markup;
            String html;
            int seq=20;
            void send(String text) {
                handle(Map.of("message",Map.of("from",sender,"chat",origin,"message_id",++seq,"text",text)));
            }
            void handle(Map<String,?> update) {
                ReflectionTestUtils.invokeMethod(bot,"handle",json.valueToTree(update));
            }
            Map<String,?> button(String label) {
                for (var row:markup.path("inline_keyboard")) for (var b:row)
                    if (b.path("text").asText().startsWith(label) && b.has("callback_data"))
                        return Map.of("callback_query",Map.of("id","callback-"+(++seq),"from",sender,
                                "data",b.path("callback_data").asText(),"message",Map.of("chat",origin,
                                "message_id",5,"reply_markup",markup)));
                throw new AssertionError("Нет кнопки «"+label+"» на шаге "+html);
            }
            void click(String label) { handle(button(label)); }
        }
        var tg=new PrivateChat();
        when(telegram.sendMessage(eq(chat),anyString(),any(),isNull())).thenAnswer(inv->{
            tg.html=inv.getArgument(1);
            tg.markup=json.valueToTree((Object)inv.getArgument(2));
            return json.valueToTree(Map.of("message_id",5));
        });
        doAnswer(inv->{
            tg.html=inv.getArgument(2);
            tg.markup=json.valueToTree((Object)inv.getArgument(3));
            return null;
        }).when(telegram).editMessage(eq(chat),eq(5L),anyString(),any());

        tg.send("/brands");
        tg.click(title);
        assertThat(tg.html).contains("2 из 3","Кира");
        tg.click("Мои задания");
        tg.click("Нужна ссылка");
        assertThat(tg.html).contains(initial.at("/jobs/0/title").asText(),expires,"$3.00","$20.00");
        tg.send("/brands");
        tg.click(title);
        tg.click("Кира");
        assertThat(tg.markup.toString()).contains(initial.at("/profiles/0/username").asText());
        tg.click("Выбрать ролик");
        tg.click("Shorts");
        tg.click("Показать варианты");
        assertThat(tg.markup.toString()).contains("Взять ролик 2").doesNotContain("Взять ролик 3");
        var book=tg.button("Взять ролик 1");
        tg.handle(book);
        tg.handle(book);
        var booked=view(creator);
        assertThat(booked.path("pending").asInt()).isEqualTo(3);
        assertThat(booked.path("jobs").size()).isEqualTo(3);
        var task=booked.at("/jobs/0");
        String job=task.path("id").asText();
        assertThat(task.path("videoId").asText()).isIn(x,y);
        String fourth=x.equals(task.path("videoId").asText()) ? y : x;
        post(creator,"reserve",choice(fourth,List.of(YT))).andExpect(status().isBadRequest());
        tg.send("/brands");
        tg.click(title);
        assertThat(tg.html).contains("3 из 3");
        tg.click("Кира");
        assertThat(tg.markup.toString()).doesNotContain("Выбрать ролик");
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(6100);

        tg.click("Мои задания");
        tg.click("Нужна ссылка");
        tg.click("Я опубликовал · Shorts");
        scrape(1000);
        tg.send(shortsUrl());
        assertThat(tg.html).contains("Сверяем пост с исходником");
        assertThat(view(creator).path("pending").asInt()).isEqualTo(3);
        approve(job,YT);
        assertThat(view(creator).path("pending").asInt()).isEqualTo(2);
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(6100);
        tg.click("Обновить");
        scrape(2000);
        tg.click("Выбрать для оплаты");
        assertThat(tg.html).contains("Просмотров: 2000","$6.00");
        var confirm=tg.button("Зафиксировать и подать");
        scrape(9000);
        tg.handle(confirm);
        tg.handle(confirm);
        assertThat(tg.html).contains("На модерации","2000 просмотров");
        var result=view(creator).at("/jobs/0");
        assertThat(result.get("id").asText()).isEqualTo(job);
        assertThat(result.get("status").asText()).isEqualTo("SUBMITTED");
        assertThat(result.get("views").asLong()).isEqualTo(2000);
        assertThat(result.get("selectedPlatform").asText()).isEqualTo(YT);
        assertThat(longColumn("select user_id from studio_profile where telegram_id=?",chat)).isEqualTo(creator.id());
        assertThat(longColumn("select count(*) from brand_task where creator_id=? and application_id is not null",creator.id())).isEqualTo(1);
    }

    @Test
    void rightsApplyToEveryPlatformEvenAfterRetryAndSelectionKeepsSecondOptionAvailable() {
        connect(creator,TT);
        connect(creator,YT);
        String key=act(owner,"upload",Map.of("contentType","video/mp4","filename","intro.mp4")).get("key").asText();
        var body=Map.of("title","Реклама · синтетический профиль","characterId",ch,"key",key,"allowedPlatforms",List.of(YT));
        var uploaded=act(owner,"video",body);
        String video=uploaded.path("id").asText();
        var replay=act(owner,"video",Map.of("title","Другая площадка","characterId",ch,"key",key,"allowedPlatforms",List.of(TT)));
        assertThat(replay.path("allowedPlatforms")).isEqualTo(uploaded.path("allowedPlatforms"));
        assertThat(view(owner).at("/videos/0/allowedPlatforms/0").asText()).isEqualTo(YT);
        assertThat(act(creator,"options",choice(video,List.of(TT))).path("options").size()).isZero();
        post(creator,"reserve",choice(video,List.of(YT,TT))).andExpect(status().isBadRequest());
        assertThat(view(owner).at("/config/reserved").asLong()).isZero();
        String other=add();
        assertThat(act(creator,"options",choice(video,List.of(YT))).path("options").size()).isEqualTo(2);
        reserve(video,List.of(YT));
        assertThat(act(creator,"options",choice(video,List.of(YT))).at("/options/0/id").asText()).isEqualTo(other);
    }

    private UUID openPause() {
        return jdbc.queryForObject("select id from brand_scrape_pause where resolved_at is null",UUID.class);
    }

    private int restoreAfterQuotaCheck(UUID incident) {
        return jdbc.update("""
                update brand_scrape_pause set resolved_at=clock_timestamp(),resolution_ref=?
                where id=? and resolved_at is null
                """,UUID.randomUUID(),incident);
    }

    @org.junit.jupiter.api.AfterEach
    void closeSyntheticQuotaIncident(org.junit.jupiter.api.TestInfo test) {
        if (test.getTestMethod().orElseThrow().getName().startsWith("quota"))
            jdbc.queryForList("select id from brand_scrape_pause where resolved_at is null",UUID.class)
                    .forEach(this::restoreAfterQuotaCheck);
    }

    private void assertQuotaHold(UUID id,String status,int slots) {
        assertThat(jdbc.queryForObject("select status from brand_task where id=?",String.class,id)).isEqualTo(status);
        assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isEqualTo(slots);
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        assertThat(longColumn("select count(*) from brand_penalty where creator_id=?",creator.id())).isZero();
        assertThat(view(owner).at("/config/reserved").asLong()).isEqualTo(2100);
    }

    private void pastBooking(UUID id) {
        jdbc.update("""
                update brand_task set created_at=now()-interval '24 hours 1 minute',
                expires_at=now()-interval '1 minute' where id=?
                """,id);
    }

    @Test void quota402FirstPublicationKeepsReservationAndDoesNotRefetchOnReplay() {
        connect(creator,YT);
        UUID id=UUID.fromString(reserve(add(),List.of(YT)));
        var pub=Map.of("jobId",id.toString(),"platform",YT,"url",shortsUrl());
        var before=jdbc.queryForMap("select created_at,expires_at,rate,cap,selected_platform from brand_task where id=?",id);
        doThrow(new ScrapeCreatorsException(402,"fixture quota")).when(api).video(any(),anyString());
        post(creator,"publish",pub).andExpect(status().isBadRequest());
        post(creator,"publish",pub).andExpect(status().isBadRequest());
        assertQuotaHold(id,"RESERVED",1);
        assertThat(jdbc.queryForMap("select created_at,expires_at,rate,cap,selected_platform from brand_task where id=?",id)).isEqualTo(before);
        assertThat(view(creator).path("pending").asInt()).isOne();
        assertThat(longColumn("select count(*) from brand_post where task_id=?",id)).isZero();
        assertThat(longColumn("select count(*) from brand_quote where task_id=?",id)).isZero();
        verify(api,times(1)).video(any(),anyString());
    }

    @Test void quota402ExpiredBookingNeverBecomesAbsenceAndStopsScheduledRetries() {
        connect(creator,YT);
        UUID id=UUID.fromString(reserve(add(),List.of(YT)));
        pastBooking(id);
        var source=mock(ScrapeCreatorsClient.class);
        when(source.isConfigured()).thenReturn(true);
        doThrow(new ScrapeCreatorsException(402,"fixture quota")).when(source).get(anyString(),anyMap());
        var real=new ru.trafficmarkering.brand.BrandProfileCheck(jdbc,source,quota);
        when(profiles.confirmedAbsent(id)).thenAnswer(i->real.confirmedAbsent(id));
        for (int i=0;i<5;i++) {
            assignments.expire();
            assertQuotaHold(id,"INSPECTION",1);
            assertThat(view(creator).path("pending").asInt()).isOne();
            jdbc.update("update brand_task set inspect_after=now()-interval '1 second' where id=?",id);
        }
        assertThat(longColumn("select count(*) from brand_review_event where task_id=? and outcome='ABSENCE_VERIFIED'",id)).isZero();
        assertThat(longColumn("select inspection_attempts from brand_task where id=?",id)).isOne();
        assertThat(openPause()).isNotNull();
        verify(source,times(1)).get(eq("/v1/youtube/channel/shorts"),anyMap());
    }

    @Test void quota402QuoteAt167h59SurvivesDeadlineOnceWithoutChangingPublishedViews() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        approve(job,YT);
        clearInvocations(api);
        var args=Map.of("jobId",job,"platform",YT);
        var postData=jdbc.queryForMap("select url,video_key,views,verified from brand_post where task_id=?",id);
        doThrow(new ScrapeCreatorsException(402,"fixture quota")).when(api).video(any(),anyString());
        var q=act(creator,"quote",args);
        assertThat(q.get("state").asText()).isEqualTo("UNAVAILABLE");
        assertThat(q.path("quoteId").asText()).isNotBlank();
        assertThat(q.path("capturedAt").asText()).isNotBlank();
        assertThat(q.path("amount").isNull() || q.path("amount").isMissingNode()).isTrue();
        assertThat(act(creator,"quote",args)).isEqualTo(q);
        var frozen=jdbc.queryForMap("select id,captured_at,expires_at from brand_quote where task_id=?",id);
        assertThat(frozen.get("id").toString()).isEqualTo(q.get("quoteId").asText());
        assertThat(((java.sql.Timestamp)frozen.get("captured_at")).toInstant()).isEqualTo(Instant.parse(q.get("capturedAt").asText()));
        jdbc.update("update brand_post set published_at=now()-interval '168 hours 1 minute' where task_id=?",id);
        assignments.expire();
        assertQuotaHold(id,"PUBLISHED",1);
        assertThat(act(creator,"quote",args)).isEqualTo(q);
        verify(api,times(1)).video(any(),anyString());
        reset(api);
        assertThat(restoreAfterQuotaCheck(openPause())).isOne();
        scrape(999999);
        var choice=Map.of("jobId",job,"platform",YT,"quoteId",q.path("quoteId").asText());
        act(creator,"pay",choice);
        post(creator,"pay",choice).andExpect(status().isBadRequest());
        post(creator,"quote",args).andExpect(status().isBadRequest());
        assignments.expire();
        verifyNoInteractions(api);
        assertQuotaHold(id,"REVIEW",1);
        assertThat(jdbc.queryForMap("select id,captured_at,expires_at from brand_quote where task_id=?",id)).isEqualTo(frozen);
        assertThat(jdbc.queryForMap("select url,video_key,views,verified from brand_post where task_id=?",id)).isEqualTo(postData);
        assertThat(longColumn("select count(*) from brand_task where id=? and selected_platform=? and captured_at=? and views is null",
                id,YT,frozen.get("captured_at"))).isOne();
        assertThat(reviewRow(job,"MEASUREMENT").path("quoteId").asText()).isEqualTo(q.path("quoteId").asText());
    }

    @Test void quota402BeforeMatchHoldsSlotUntilComparedAndNeverMeasuresAgain() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        clearInvocations(api);
        doThrow(new ScrapeCreatorsException(402,"fixture quota")).when(api).video(any(),anyString());
        var choice=quote(job,YT);
        assertThat(quote(job,YT)).isEqualTo(choice);
        verify(api,times(1)).video(any(),anyString());
        assertThat(act(creator,"pay",choice).at("/jobs/0/awaitingMatch").asBoolean()).isTrue();
        reset(api);
        advanceBeyondWindow(id);
        approve(job,YT);
        assignments.expire();
        verifyNoInteractions(api);
        assertQuotaHold(id,"REVIEW",1);
        assertThat(view(creator).path("pending").asInt()).isZero();
        assertThat(longColumn("""
                select count(*) from brand_task t join brand_quote q on q.task_id=t.id
                 where t.id=? and q.id=? and q.captured_at=t.captured_at and t.views is null
                """,id,UUID.fromString(choice.get("quoteId")))).isOne();
    }

    @Test void quotaControl400AndForeignAuthorCannotRegisterAndCorrectSourceCanRecover() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        UUID id=UUID.fromString(job);
        var pub=Map.of("jobId",job,"platform",YT,"url",shortsUrl());
        doThrow(new ScrapeCreatorsException(400,"fixture input")).when(api).video(any(),anyString());
        assertThat(post(creator,"publish",pub).andExpect(status().isBadRequest()).body()).contains("Проверьте ссылку");
        doReturn(new ScrapeVideo("foreign","other",12000L,null,null,null,null,Instant.now()))
                .when(api).video(any(),anyString());
        assertThat(post(creator,"publish",pub).andExpect(status().isBadRequest()).body()).contains("другого аккаунта");
        assertQuotaHold(id,"RESERVED",1);
        assertThat(longColumn("select count(*) from brand_post where task_id=?",id)).isZero();
        scrape(2300);
        act(creator,"publish",pub);
        act(creator,"publish",pub);
        verify(api,times(3)).video(any(),anyString());
        assertThat(longColumn("select count(*) from brand_post where task_id=? and not verified and views=2300",id)).isOne();
        assertQuotaHold(id,"RESERVED",1);
        approve(job,YT);
        assertQuotaHold(id,"PUBLISHED",1);
    }

    @Test void quota402PauseSurvivesRollbackAnd24hAndRecoveryStillChecksPostTime() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        UUID id=UUID.fromString(job);
        var pub=Map.of("jobId",job,"platform",YT,"url",shortsUrl());
        doThrow(new ScrapeCreatorsException(402,"fixture quota")).when(api).video(any(),anyString());
        assertThat(post(creator,"publish",pub).andExpect(status().isBadRequest()).body()).contains("лимита источника");
        UUID incident=openPause();
        pastBooking(id);
        var dates=jdbc.queryForMap("select created_at,expires_at,rate,cap from brand_task where id=?",id);
        assignments.expire();
        var body=Map.of("platform",YT,"decision","RECHECK","reason","Проверка исчерпанного источника");
        assertThat(postAs(superAdmin(),body,"/api/brand/reviews/{id}",job).andExpect(status().isOk())
                .json().path("outcome").asText()).isEqualTo("UNRESOLVED");
        verify(profiles,never()).confirmedAbsent(id);
        post(creator,"publish",pub).andExpect(status().isBadRequest());
        assertThat(longColumn("select inspection_attempts from brand_task where id=?",id)).isZero();
        verify(api,times(1)).video(any(),anyString());
        assertQuotaHold(id,"INSPECTION",1);
        assertThat(restoreAfterQuotaCheck(UUID.randomUUID())).isZero();
        assertThat(openPause()).isEqualTo(incident);
        assertThat(restoreAfterQuotaCheck(incident)).isOne();

        var author=jdbc.queryForObject("select external_id from social_account where user_id=? and platform=?",
                String.class,creator.id(),YT);
        Instant deadline=((java.sql.Timestamp)dates.get("expires_at")).toInstant();
        doReturn(new ScrapeVideo(author,"fixture",2300L,null,null,null,null,deadline),
                 new ScrapeVideo(author,"fixture",2300L,null,null,null,null,deadline.minusSeconds(1)))
                .when(api).video(any(),anyString());
        assertThat(post(creator,"publish",pub).andExpect(status().isBadRequest()).body()).contains("во время брони");
        assertQuotaHold(id,"INSPECTION",1);
        act(creator,"publish",pub);
        act(creator,"publish",pub);
        verify(api,times(3)).video(any(),anyString());
        assertThat(longColumn("select count(*) from brand_post where task_id=? and not verified and views=2300",id)).isOne();
        assertQuotaHold(id,"INSPECTION",1);
        approve(job,YT);
        assertQuotaHold(id,"PUBLISHED",1);
        assertThat(jdbc.queryForMap("select created_at,expires_at,rate,cap from brand_task where id=?",id)).isEqualTo(dates);
    }

    @Test void quota402SharedAcrossBrandPlatformsWithoutChangingActiveQuoteOrLettingStaleReceiptResume() {
        connect(creator,TT);
        connect(creator,YT);
        String job=reserve(add(),List.of(YT,TT));
        UUID id=UUID.fromString(job);
        scrape(1100);
        act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
        approve(job,YT);
        clearInvocations(api);
        doThrow(new ScrapeCreatorsException(402,"fixture quota")).when(api).video(any(),anyString());
        var tt=Map.of("jobId",job,"platform",TT,"url","https://www.tiktok.com/@kira/video/"+creator.id()+"12345678");
        post(creator,"publish",tt).andExpect(status().isBadRequest());
        UUID incident=openPause();
        var params=Map.of("jobId",job,"platform",YT);
        var q=act(creator,"quote",params);
        assertThat(q.path("state").asText()).isEqualTo("UNAVAILABLE");
        assertThat(q.path("capturedAt").asText()).isNotBlank();
        assertThat(act(creator,"quote",params)).isEqualTo(q);
        verify(api,times(1)).video(any(),anyString());
        assertQuotaHold(id,"PUBLISHED",2);
        assertThat(restoreAfterQuotaCheck(incident)).isOne();
        post(creator,"publish",tt).andExpect(status().isBadRequest());
        UUID next=openPause();
        assertThat(next).isNotEqualTo(incident);
        assertThat(restoreAfterQuotaCheck(incident)).isZero();
        post(creator,"publish",tt).andExpect(status().isBadRequest());
        assertThat(openPause()).isEqualTo(next);
        verify(api,times(2)).video(any(),anyString());
        assertThat(restoreAfterQuotaCheck(next)).isOne();
        scrape(8000);
        assertThat(act(creator,"quote",params)).isEqualTo(q);
        verify(api,times(2)).video(any(),anyString());
        assertQuotaHold(id,"PUBLISHED",2);
        assertThat(longColumn("select views from brand_post where task_id=?",id)).isEqualTo(1100);
    }

    @Test void quota402NoRetroactiveQuoteAfter168hAndNoMissedBookingPenalty() {
        String job=pendingPost();
        UUID id=UUID.fromString(job);
        approve(job,YT);
        clearInvocations(api);
        doThrow(new ScrapeCreatorsException(402,"fixture quota")).when(api).video(any(),anyString());
        var args=Map.of("jobId",job,"platform",YT);
        var q=act(creator,"quote",args);
        assertThat(q.path("state").asText()).isEqualTo("UNAVAILABLE");
        assertThat(restoreAfterQuotaCheck(openPause())).isOne();
        scrape(500000);
        jdbc.update("update brand_post set published_at=published_at-interval '7 minutes' where task_id=?",id);
        jdbc.update("update brand_quote set captured_at=captured_at-interval '7 minutes',expires_at=expires_at-interval '7 minutes' where task_id=?",id);
        var frozen=jdbc.queryForMap("select id,captured_at from brand_quote where task_id=?",id);
        post(creator,"quote",args).andExpect(status().isBadRequest());
        post(creator,"pay",Map.of("jobId",job,"platform",YT,"quoteId",q.path("quoteId").asText()))
                .andExpect(status().isBadRequest());
        assignments.expire();
        verify(api,times(1)).video(any(),anyString());
        assertThat(jdbc.queryForMap("select id,captured_at from brand_quote where task_id=?",id)).isEqualTo(frozen);
        assertThat(jdbc.queryForObject("select status from brand_task where id=?",String.class,id)).isEqualTo("CLOSED");
        assertThat(longColumn("select count(*) from brand_slot where task_id=?",id)).isOne();
        assertThat(longColumn("select count(*) from brand_penalty where creator_id=?",creator.id())).isZero();
        assertThat(longColumn("select count(*) from application where brand_task_id=?",id)).isZero();
        assertThat(longColumn("select views from brand_post where task_id=?",id)).isEqualTo(1100);
    }

    @Test void quota402TwoInFlightInspectionsShareOneDurableIncidentAcrossWorkers() throws Exception {
        connect(creator,YT);
        UUID id=UUID.fromString(reserve(add(),List.of(YT)));
        pastBooking(id);
        var source=mock(ScrapeCreatorsClient.class);
        when(source.isConfigured()).thenReturn(true);
        var bothStarted=new CountDownLatch(2);
        when(source.get(anyString(),anyMap())).thenAnswer(i->{
            bothStarted.countDown();
            if (!bothStarted.await(10,TimeUnit.SECONDS)) throw new AssertionError("second in-flight check did not start");
            throw new ScrapeCreatorsException(402,"fixture quota");
        });
        var data=Objects.requireNonNull(jdbc.getDataSource());
        java.util.function.Supplier<ru.trafficmarkering.brand.BrandProfileCheck> worker=()->{
            var connection=new org.springframework.jdbc.core.JdbcTemplate(data);
            var guard=new ru.trafficmarkering.brand.BrandScrapeQuota(connection,
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(data));
            return new ru.trafficmarkering.brand.BrandProfileCheck(connection,source,guard);
        };
        try (var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->worker.get().confirmedAbsent(id));
            var b=pool.submit(()->worker.get().confirmedAbsent(id));
            assertThat(a.get(15,TimeUnit.SECONDS)).isFalse();
            assertThat(b.get(15,TimeUnit.SECONDS)).isFalse();
        }
        UUID incident=openPause();
        assertThat(worker.get().confirmedAbsent(id)).isFalse();
        assignments.expire();
        assertThat(openPause()).isEqualTo(incident);
        verify(source,times(2)).get(anyString(),anyMap());
        verify(profiles,never()).confirmedAbsent(id);
        assertQuotaHold(id,"INSPECTION",1);
    }
}
