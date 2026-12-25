package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.service.storage.FileStorage;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import static ru.trafficmarkering.brand.BrandInput.*;

@Component
@RequiredArgsConstructor
class BrandQueries {
    private final JdbcTemplate db;
    private final FileStorage storage;
    private final BrandBilling billing;

    List<Map<String,Object>> rows(String sql, Object... args) {
        var result=db.queryForList(sql,args);
        for (var row:result) {
            for (var e:row.entrySet()) {
                if (e.getValue() instanceof Timestamp ts) e.setValue(ts.toInstant().toString());
                else if (e.getValue() instanceof UUID uuid) e.setValue(uuid.toString());
            }
        }
        return result;
    }

    record Terms(long cap,int delay,int goal,long bonus) {}
    Terms terms(UUID id,Long uid) {
        return db.queryForObject("""
                select coalesce(b.cap,1000),coalesce(b.delay,0),coalesce(s.goal,b.goal,0),coalesce(s.bonus,b.bonus,0)
                from campaign c left join brand_config b on b.campaign_id=c.id
                left join brand_series s on s.campaign_id=c.id and s.creator_id=?
                where c.id=?
                """,(r,n)->new Terms(r.getLong(1),r.getInt(2),r.getInt(3),r.getLong(4)),uid,id);
    }

    int pending(long uid) {
        return db.queryForObject("select count(*) from brand_task where creator_id=? and status='RESERVED'",Integer.class,uid);
    }

    Instant blocked(long uid) {
        var result=db.queryForObject("select max(blocked_until) from brand_penalty where creator_id=? and blocked_until>now()",Timestamp.class,uid);
        return result==null?null:result.toInstant();
    }

    Map<String,Object> view(Campaign c, Long uid, boolean owner) {
        UUID id=c.getId();
        Terms t=terms(id,uid);
        long reserved=billing.reserved(id);
        var config=map("rate",c.getRatePerThousandKopecks(),"bonus",t.bonus(),"goal",t.goal(),
                "cap",t.cap(),"delay",t.delay(),"minViews",c.getMinPaidViews(),"maxViews",c.getMaxPaidViews(),
                "free",Math.max(0,c.remainingKopecks()-reserved),"reserved",reserved,"spent",c.getSpentKopecks(),"budget",c.getBudgetKopecks());
        config.put("approved",db.queryForObject("select count(*) from brand_task where creator_id=? and campaign_id=? and status='APPROVED'",Integer.class,uid,id));
        config.put("awarded",db.queryForObject("select exists(select from brand_series where creator_id=? and campaign_id=? and awarded_id is not null)",Boolean.class,uid,id));
        var inspections=owner?rows("""
                select t.id,v.title,t.created_at as "createdAt",t.expires_at as "expiresAt",
                  string_agg(bp.platform||' @'||bp.username,', ') as usernames
                from brand_task t join brand_video v on v.id=t.video_id join brand_slot sl on sl.task_id=t.id
                  join brand_profile bp on bp.id=sl.profile_id
                where t.campaign_id=? and t.status='INSPECTION' group by t.id,v.title order by t.expires_at
                """,id):List.of();
        var characters=rows("""
                select ch.id,ch.name,ch.bio,ch.instructions,ch.examples,ch.avatars, ch.enabled, ch.rate as "customRate",
                  coalesce(ch.rate,c.rate_per_thousand_kopecks) as rate,
                  (select count(distinct bp.creator_id) from brand_profile bp join social_account s on s.id=bp.account_id
                   where bp.character_id=ch.id and not bp.archived and s.status='ACTIVE' and s.user_id=bp.creator_id) as chosen,
                  (select count(distinct t.creator_id) from brand_task t join brand_video v on v.id=t.video_id
                   join brand_post p on p.task_id=t.id where v.character_id=ch.id and p.published_at>=now()-interval '7 days') as active,
                  (select max(v.created_at) from brand_video v where v.character_id=ch.id and v.enabled) as "lastUpload",
                  (select count(*) from brand_video v where v.character_id=ch.id and v.enabled and not exists
                    (select from brand_task t where t.video_id=v.id and t.creator_id=? and t.status<>'EXPIRED')
                    and exists (select from campaign_platform cp where cp.campaign_id=c.id and
                        (select count(*) from brand_slot s where s.video_id=v.id and s.platform=cp.platform)<3)) as available
                from brand_character ch join campaign c on c.id=ch.campaign_id
                where c.id=? and (ch.enabled or ? or exists (select from brand_profile p where p.character_id=ch.id and p.creator_id=?))
                order by ch.created_at
                """,uid,id,owner,uid);
        for (var ch:characters) {
            String keys=(String)ch.get("avatars");
            List<String> files=keys.isEmpty()?List.of():List.of(keys.split(","));
            ch.put("avatarKeys",owner?files:List.of());
            ch.put("avatars",files.stream().map(storage::presignedUrl).toList());
        }
        var profiles=rows("""
                select p.id,p.character_id as "characterId",p.platform,p.account_id as "accountId",p.username
                from brand_profile p join brand_character ch on ch.id=p.character_id
                where p.creator_id=? and ch.campaign_id=? and not p.archived order by p.platform
                """,uid,id);
        var accounts=rows("""
                select id,coalesce(username,display_name,external_id) as username,platform from social_account
                where user_id=? and status='ACTIVE' and platform in ('TIKTOK','YOUTUBE_SHORTS','INSTAGRAM')
                order by platform,username
                """,uid);
        var videos=owner?rows("""
                select v.id,v.character_id as "characterId",v.title,v.enabled,v.created_at as "createdAt",v.file_key,
                (select count(*) from brand_task t where t.video_id=v.id and t.status<>'EXPIRED') as uses
                from brand_video v where v.campaign_id=? order by v.created_at desc limit 100
                """,id):List.<Map<String,Object>>of();
        videos.forEach(this::preview);
        return map("id",id.toString(),"title",c.displayTitle(),"owner",owner,"active",c.acceptsApplicationsAt(Instant.now()),
                "platforms",c.getPlatforms().stream().map(Enum::name).sorted().toList(),"config",config,
                "pending",pending(uid),"blockedUntil",Objects.toString(blocked(uid),null),"characters",characters,
                "inspections",inspections,"profiles",profiles,"accounts",accounts,"jobs",jobs(id,uid),"videos",videos,"stats",owner?stats(id,0):List.of());
    }

    Map<String,Object> library(UUID campaign,UUID character,long offset) {
        var videos=rows("""
                select v.id,v.character_id as "characterId",v.title,v.enabled,v.created_at as "createdAt",v.file_key,
                (select count(*) from brand_task t where t.video_id=v.id and t.status<>'EXPIRED') as uses
                from brand_video v where v.campaign_id=? and v.character_id=? order by v.created_at desc,v.id limit 31 offset ?
                """,campaign,character,offset);
        var page=videos.stream().limit(30).toList();
        page.forEach(this::preview);
        return map("videos",page,"hasMore",videos.size()>30);
    }

    void preview(Map<String,Object> row) {
        row.put("previewUrl",storage.presignedUrl((String)row.remove("file_key")));
    }

    private List<Map<String,Object>> jobs(UUID id,long uid) {
        var jobs=rows("""
                select t.id,v.character_id as "characterId",v.id as "videoId",v.title,v.file_key,t.status,
                t.expires_at as "expiresAt", t.rate,t.cap,t.delay,t.selected_platform as "selectedPlatform", t.views,
                (select a.brand_bonus_kopecks from application a where a.id=t.application_id) as "bonusPaid",
                (select a.accrued_kopecks from application a where a.id=t.application_id) as earned,
                t.min_views as "minViews",t.max_views as "maxViews",
                (select string_agg(s.platform,',' order by s.platform) from brand_slot s where s.task_id=t.id) as platforms
                from brand_task t join brand_video v on v.id=t.video_id
                where t.campaign_id=? and t.creator_id=? order by t.created_at desc
                """,id,uid);
        var posts=rows("""
                select p.task_id,p.platform,p.url,p.views,p.published_at as "publishedAt",
                p.published_at+t.delay*interval '1 hour' as "opensAt", p.published_at+interval '168 hours' as deadline
                from brand_post p join brand_task t on t.id=p.task_id where t.campaign_id=? and t.creator_id=?
                order by p.published_at
                """,id,uid);
        var byTask=new HashMap<Object,List<Map<String,Object>>>();
        for (var post:posts) byTask.computeIfAbsent(post.remove("task_id"),k->new ArrayList<>()).add(post);
        for (var job:jobs) {
            String file=(String)job.remove("file_key");
            boolean available=Set.of("RESERVED","PUBLISHED").contains(job.get("status"))
                    && Instant.parse((String)job.get("expiresAt")).isAfter(Instant.now());
            job.put("downloadUrl",available?storage.presignedUrl(file,"offer-"+job.get("videoId")
                    +file.substring(Math.max(0,file.lastIndexOf('.'))),false):null);
            String platforms=(String)job.get("platforms");
            job.put("platforms",platforms==null?List.of():List.of(platforms.split(",")));
            job.put("links",byTask.getOrDefault(job.get("id"),List.of()));
        }
        return jobs;
    }

    List<Map<String,Object>> stats(UUID campaign,int days) {
        var out=rows("""
                with jobs as (select v.character_id,t.id,t.creator_id,(select sum(p.views) from brand_post p where p.task_id=t.id) as views,
                        (select count(p.views) from brand_post p where p.task_id=t.id) as measured,
                        (t.status='APPROVED')::integer as paid,
                        coalesce(a.accrued_kopecks,0) as spent,
                        (select count(*) from brand_post p where p.task_id=t.id) as posts
                    from brand_task t join brand_video v on v.id=t.video_id left join application a on a.id=t.application_id
                    where t.campaign_id=? and t.status not in ('RESERVED','EXPIRED','INSPECTION')
                    and (?=0 or t.created_at>=now()-?*interval '24 hours'))
                select ch.id as "characterId",coalesce(sum(j.posts),0) as posts,coalesce(sum(j.views),0) as views,
                    round(sum(j.views)/nullif(sum(j.measured),0)) as average,coalesce(sum(j.paid),0) as paid,coalesce(sum(j.spent),0) as spent,count(distinct j.creator_id) as creators
                from brand_character ch left join jobs j on ch.id=j.character_id where ch.campaign_id=? group by ch.id
                """,campaign,days,days,campaign);
        for (var row:out) {
            row.put("leaders",rows("""
                    select u.name,coalesce(sum((select sum(p.views) from brand_post p where p.task_id=t.id)),0) as views,sum((select count(*) from brand_post p where p.task_id=t.id)) as posts
                    from brand_task t join brand_video v on v.id=t.video_id join users u on u.id=t.creator_id
                    where v.character_id=? and t.status not in ('RESERVED','EXPIRED','INSPECTION')
                    and (?=0 or t.created_at>=now()-?*interval '24 hours')
                    group by u.id,u.name order by views desc,posts desc limit 5
                    """,UUID.fromString((String)row.get("characterId")),days,days));
        }
        return out;
    }
}
