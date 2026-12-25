package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import ru.trafficmarkering.brand.BrandAssignments;
import ru.trafficmarkering.service.scrape.*;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrandAccountsBusinessTest extends CreatorFlowSupport {
    @MockBean ScrapeCreatorsApi api;
    @MockBean ru.trafficmarkering.brand.BrandProfileCheck profiles;
    @MockBean S3Client s3;
    @Autowired BrandAssignments assignments;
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
        post(owner,"video",body).andExpect(status().isBadRequest());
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
        when(api.video(any(),anyString())).thenAnswer(i->new ScrapeVideo(null,"creator"+creator.id(),views,10L,2L,0L,0L,Instant.now().minusMillis(50)));
    }
    private String reserve(String video,List<String> platforms) {
        return act(creator,"reserve",choice(video,platforms)).at("/jobs/0/id").asText();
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
        assertThat(act(creator,"publish",link).get("pending").asInt()).isEqualTo(2);
        post(creator,"publish",link).andExpect(status().isBadRequest());
        reserve(fourth,ALL);
        act(creator,"publish",Map.of("jobId",job,"platform",TT,"url","https://www.tiktok.com/@kira/video/"+creator.id()+"12345678"));
        act(creator,"publish",Map.of("jobId",job,"platform",IG,"url","https://www.instagram.com/reel/kira"+creator.id()+"/?igsh=x"));
        scrape(7000);
        act(creator,"pay",Map.of("jobId",job,"platform",IG));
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
        connect(creator,YT);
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
        act(owner,"resolve",Map.of("jobId",task));
        assertThat(view(owner).at("/config/reserved").asLong()).isZero();
        assertThat(longColumn("select count(*) from brand_penalty where creator_id=?",creator.id())).isZero();
    }

    @Test
    void deadlinesAndFailedMeasurement() {
        connect(creator,YT);
        String job=reserve(add(),List.of(YT));
        scrape(1000);
        act(creator,"publish",Map.of("jobId",job,"platform",YT,"url",shortsUrl()));
        doThrow(new ScrapeCreatorsException(503,"timeout")).when(api).video(any(),anyString());
        var pay=Map.of("jobId",job,"platform",YT);
        assertThat(act(creator,"pay",pay).at("/jobs/0/status").asText()).isEqualTo("REVIEW");
        act(creator,"pay",Map.of("jobId",job,"platform",YT,"claimedViews",3000,
                "recordingKey","stats-recordings/"+UUID.randomUUID()+".mp4"));
        reset(api);
        scrape(1000);
        String late=reserve(add(),List.of(YT));
        act(creator,"publish",Map.of("jobId",late,"platform",YT,"url",shortsUrl()));
        jdbc.update("update brand_post set published_at=now()-interval '168 hours' where task_id=?",UUID.fromString(late));
        jdbc.update("update brand_task set expires_at=now()-interval '6 days' where id=?",UUID.fromString(late));
        post(creator,"pay",Map.of("jobId",late,"platform",YT)).andExpect(status().isBadRequest());
        assignments.expire();
        assertThat(view(creator).at("/jobs/0/status").asText()).isEqualTo("CLOSED");
    }
}
