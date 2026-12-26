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
        return db.queryForObject("select count(*) from brand_task where creator_id=? and status in ('RESERVED','INSPECTION')",Integer.class,uid);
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
                select ch.id,ch.name,ch.bio,ch.request_id as "requestId",ch.instructions,ch.examples,ch.avatars, ch.enabled, ch.rate as "customRate",
                  coalesce(ch.rate,c.rate_per_thousand_kopecks) as rate,
                  (select count(distinct bp.creator_id) from brand_profile bp join social_account s on s.id=bp.account_id
                   where bp.character_id=ch.id and not bp.archived and s.status='ACTIVE' and s.user_id=bp.creator_id and s.external_id=bp.external_id and s.platform=bp.platform) as chosen,
                  (select count(distinct t.creator_id) from brand_task t join brand_video v on v.id=t.video_id
                   join brand_post p on p.task_id=t.id where v.character_id=ch.id and p.verified and p.published_at>=now()-interval '7 days') as active,
                  (select max(v.created_at) from brand_video v where v.character_id=ch.id and v.enabled) as "lastUpload",
                  (select count(*) from brand_delivery v where v.delivery_key is not null and v.character_id=ch.id and v.enabled and not exists
                    (select from brand_task t where t.video_id=v.id and t.creator_id=? and t.status<>'EXPIRED')
                    and exists (select from campaign_platform cp where cp.campaign_id=c.id and
                        (v.allowed_platforms is null or cp.platform=any(v.allowed_platforms)) and
                        (? or exists(select from brand_profile bp join social_account a on a.id=bp.account_id
                           where bp.creator_id=? and bp.character_id=ch.id and bp.platform=cp.platform and not bp.archived
                           and a.status='ACTIVE' and a.platform=bp.platform and a.external_id=bp.external_id
                           and a.user_id=bp.creator_id)) and
                        (select count(*) from brand_slot s where s.video_id=v.id and s.platform=cp.platform)<3)) as available
                from brand_character ch join campaign c on c.id=ch.campaign_id
                where c.id=? and (ch.enabled or ? or exists (select from brand_profile p where p.character_id=ch.id and p.creator_id=?))
                order by ch.created_at
                """,uid,owner,uid,id,owner,uid);
        for (var ch:characters) {
            if (!owner) ch.remove("requestId");
            String keys=(String)ch.get("avatars");
            List<String> files=keys.isEmpty()?List.of():List.of(keys.split(","));
            var safe=files.stream().filter(k->k.startsWith("brand/"+id+"/avatars/")).toList();
            if (owner) ch.put("legacyAvatarCount",files.size()-safe.size());
            ch.put("avatarKeys",owner?safe:List.of());
            ch.put("avatars",safe.stream().map(storage::presignedUrl).toList());
        }
        var profiles=rows("""
                select p.id,p.character_id as "characterId",p.platform,p.account_id as "accountId",p.username
                from brand_profile p join brand_character ch on ch.id=p.character_id
                join social_account s on s.id=p.account_id and s.user_id=p.creator_id
                    and s.status='ACTIVE' and s.external_id=p.external_id and s.platform=p.platform
                where p.creator_id=? and ch.campaign_id=? and not p.archived order by p.platform
                """,uid,id);
        var accounts=rows("""
                select id,coalesce(username,display_name,external_id) as username,platform from social_account
                where user_id=? and status='ACTIVE' and platform in ('TIKTOK','YOUTUBE_SHORTS','INSTAGRAM')
                order by platform,username
                """,uid);
        var videos=owner?rows("""
                select v.id,v.character_id as "characterId",v.title,v.enabled,v.created_at as "createdAt",v.delivery_key as file_key,v.delivery_key is null as "needsSeal",array_to_string(v.allowed_platforms,',') as scope,v.preview_key,v.preview_attempts,v.preview_due<=now() as due,v.preview_retried,
                (select count(*) from brand_task t where t.video_id=v.id and t.status<>'EXPIRED') as uses
                from brand_delivery v where v.campaign_id=? order by v.created_at desc limit 100
                """,id):List.<Map<String,Object>>of();
        videos.forEach(this::preview);
        return map("id",id.toString(),"title",c.displayTitle(),"owner",owner,"active",c.acceptsApplicationsAt(Instant.now()),
                "platforms",c.getPlatforms().stream().map(Enum::name).sorted().toList(),"config",config,
                "pending",pending(uid),"blockedUntil",Objects.toString(blocked(uid),null),"characters",characters,
                "inspections",inspections,"profiles",profiles,"accounts",accounts,"jobs",jobs(id,uid),"videos",videos,"stats",owner?stats(id,0):List.of());
    }

    Map<String,Object> library(UUID campaign,UUID character,long offset) {
        var videos=rows("""
                select v.id,v.character_id as "characterId",v.title,v.enabled,v.created_at as "createdAt",v.delivery_key as file_key,v.delivery_key is null as "needsSeal",array_to_string(v.allowed_platforms,',') as scope,v.preview_key,v.preview_attempts,v.preview_due<=now() as due,v.preview_retried,
                (select count(*) from brand_task t where t.video_id=v.id and t.status<>'EXPIRED') as uses
                from brand_delivery v where v.campaign_id=? and v.character_id=? order by v.created_at desc,v.id limit 31 offset ?
                """,campaign,character,offset);
        var page=videos.stream().limit(30).toList();
        page.forEach(this::preview);
        return map("videos",page,"hasMore",videos.size()>30);
    }

    void preview(Map<String,Object> row) {
        if (row.containsKey("scope")) {
            String scope=(String)row.remove("scope");
            row.put("allowedPlatforms",scope==null?null:List.of(scope.split(",")));
        }
        boolean ready=row.remove("preview_key")!=null;
        boolean exhausted=((Number)row.remove("preview_attempts")).intValue()>=3;
        boolean due=Boolean.TRUE.equals(row.remove("due"));
        boolean retried=Boolean.TRUE.equals(row.remove("preview_retried"));
        row.put("previewStatus",ready?"READY":exhausted && due?"FAILED":"PENDING");
        row.put("canRetryPreview",!ready && exhausted && due && !retried);
        String key=(String)row.remove("file_key");
        row.put("previewUrl",key==null?null:storage.presignedUrl(key));
    }

    private List<Map<String,Object>> jobs(UUID id,long uid) {
        var jobs=rows("""
                select t.id,v.character_id as "characterId",v.id as "videoId",v.title,v.delivery_key as file_key,t.status,r.id as revised_id,r.amount as revised_amount,
                t.expires_at as "expiresAt",t.awaiting_match as "awaitingMatch", t.rate,t.cap,t.delay,t.goal,t.bonus,t.instructions,t.captured_at as "capturedAt",t.selected_platform as "selectedPlatform", t.views,
                (select a.brand_bonus_kopecks from application a where a.id=t.application_id) as "bonusPaid",
                (select a.accrued_kopecks from application a where a.id=t.application_id) as earned,
                t.min_views as "minViews",t.max_views as "maxViews",
                t.eligibility_hold as "eligibilityHold", t.proof_issue as "proofIssue",
                case when t.status='REVIEW' then t.manual_claimed_views end as "claimedViews",
                (t.selected_platform is not null and t.status in ('PUBLISHED','RESERVED','INSPECTION','REVIEW','SUBMITTED')
                  and not exists(select from brand_slot os join brand_profile bp on bp.id=os.profile_id
                    join social_account sa on sa.id=bp.account_id where os.task_id=t.id and os.video_id=t.video_id
                    and os.platform=t.selected_platform and bp.character_id=v.character_id and bp.creator_id=t.creator_id
                    and bp.platform=os.platform and btrim(bp.external_id)<>'' and sa.user_id=t.creator_id
                    and sa.platform=bp.platform and sa.external_id=bp.external_id and sa.status='ACTIVE'
                    and not exists(select from social_account other where other.platform=bp.platform
                      and other.external_id=bp.external_id and other.user_id<>t.creator_id and other.status='ACTIVE'))) as "reconnectRequired",
                coalesce(cp.needs_replacement,false) as "legacyProofRequired",
                (select e.reason from brand_review_event e where e.task_id=t.id and
                 e.outcome in ('RETURN_PROOF','REQUEST_PROOF','MISMATCH','DECLINE_ELIGIBILITY','ELIGIBILITY','RESTORED') order by e.id desc limit 1) as "reviewReason",
                (select string_agg(s.platform,',' order by s.platform) from brand_slot s where s.task_id=t.id) as platforms
                from brand_task t join brand_delivery v on v.id=t.video_id
                left join brand_current_proof cp on cp.task_id=t.id
                left join brand_quote r on r.task_id=t.id and r.platform=t.selected_platform
                   and r.reconfirm_amount and t.status='PUBLISHED' and r.captured_at=t.captured_at
                where t.campaign_id=? and t.creator_id=? order by t.created_at desc
                """,id,uid);
        var posts=rows("""
                select p.task_id,p.platform,p.url,p.views,p.verified,p.video_key as "videoKey",p.registered_at as "registeredAt",
                q.id as qid,q.captured_at as qat,q.views as qviews,q.amount as qamount,q.expires_at as qexp,
                p.published_at as "publishedAt",
                p.published_at+t.delay*interval '1 hour' as "opensAt", p.published_at+interval '168 hours' as deadline
                from brand_post p join brand_task t on t.id=p.task_id
                left join brand_quote q on q.task_id=t.id and q.platform=p.platform and q.expires_at>now()
                 and t.selected_platform is null and t.status in ('PUBLISHED','INSPECTION','RESERVED')
                 and (q.measuring_until is null or q.measuring_until<=now())
                where t.campaign_id=? and t.creator_id=?
                order by p.published_at
                """,id,uid);
        var byTask=new HashMap<Object,List<Map<String,Object>>>();
        for (var post:posts) {
            Object q=post.remove("qid"),views=post.remove("qviews"),amount=post.remove("qamount");
            Object at=post.remove("qat"),exp=post.remove("qexp");
            if (q!=null) post.put("quote",map("quoteId",q,"capturedAt",at,"expiresAt",exp,
                    "amount",amount,"views",views,"unavailable",views==null,"state",views==null?"UNAVAILABLE":"READY"));
            byTask.computeIfAbsent(post.remove("task_id"),k->new ArrayList<>()).add(post);
        }
        for (var job:jobs) {
            Object revised=job.remove("revised_id"),amount=job.remove("revised_amount");
            if (revised!=null) job.put("revised",map("quoteId",revised,"amount",amount));
            String file=(String)job.remove("file_key");
            boolean available=file!=null && Set.of("RESERVED","PUBLISHED").contains(job.get("status"))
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
        // Размещения считаем по дате публикации. Подтверждённый вручную замер
        // относится только к выбранной ссылке. До проверки сохраняем данные источника.
        String observed="""
                with observed as (
                    select v.character_id,v.id as video_id,v.title,t.creator_id,p.platform,sl.profile_id,
                        case when t.status='APPROVED' and a.status='APPROVED'
                            and a.fraud_status is distinct from 'FRAUD' and a.stats_recording_key is not null
                            and t.selected_platform=p.platform then a.views else p.views end as views
                    from brand_post p join brand_task t on t.id=p.task_id join brand_video v on v.id=t.video_id
                    join brand_slot sl on sl.task_id=t.id and sl.platform=p.platform
                    left join application a on a.id=t.application_id
                    where t.campaign_id=? and p.verified and (?=0 or p.published_at>=now()-?*interval '24 hours')
                )
                """;
        // Одобрения относятся к периоду решения. Объём замера не обозначает оплаченное
        // число просмотров. Холд, лимит, снижение и бонус отражаются в денежных суммах.
        String decisions="""
                , decisions as (
                    select v.character_id,coalesce(t.selected_platform,a.platform) as platform,
                        t.status='APPROVED' and a.status='APPROVED'
                            and a.fraud_status is distinct from 'FRAUD' as approved,
                        a.views,a.accrued_kopecks,a.credited_kopecks,a.brand_bonus_kopecks,
                        a.fraud_status='FRAUD' as fraud,
                        (t.status in ('REVIEW','SUBMITTED') and a.fraud_status is distinct from 'FRAUD') as review
                    from brand_task t join brand_video v on v.id=t.video_id left join application a on a.id=t.application_id
                    where t.campaign_id=? and t.status in ('APPROVED','SUBMITTED','REVIEW','REJECTED')
                      and (?=0 or coalesce(a.moderated_at,t.captured_at,a.submitted_at)>=now()-?*interval '24 hours')
                ), totals as (
                    select character_id,platform,count(*) filter(where approved) as approved,
                           sum(views) filter(where approved) as approved_views,
                           count(*) filter(where fraud) as fraud,count(*) filter(where review) as review,
                           sum(accrued_kopecks) as accrued,sum(credited_kopecks) as credited,
                           sum(least(coalesce(brand_bonus_kopecks,0),accrued_kopecks)) as series_bonus
                    from decisions group by grouping sets ((character_id),(character_id,platform))
                    having grouping(platform)=1 or platform is not null
                ), placements as (
                    select character_id,platform,count(*) as posts,count(views) as measured,
                           sum(views) as views,round(avg(views)) as average,
                           count(distinct creator_id) as creators,count(distinct profile_id) as active
                    from observed group by grouping sets ((character_id),(character_id,platform))
                )
                """;
        String metrics="""
                coalesce(p.posts,0) as posts,coalesce(p.measured,0) as measured,p.views,p.average,
                coalesce(p.creators,0) as creators,coalesce(p.active,0) as active,
                coalesce(a.approved,0) as approved,a.approved_views as "approvedViews",
                coalesce(a.fraud,0) as fraud,coalesce(a.review,0) as review,
                coalesce(a.accrued,0) as accrued,coalesce(a.credited,0) as credited,
                coalesce(a.series_bonus,0) as "seriesBonus"
                """;
        var out=rows(observed+decisions+"""
                select ch.id as "characterId",
                """+metrics+"""
                from brand_character ch left join placements p on p.character_id=ch.id and p.platform is null
                left join totals a on a.character_id=ch.id and a.platform is null
                where ch.campaign_id=? order by ch.created_at,ch.id
                """,campaign,days,days,campaign,days,days,campaign);
        var platforms=rows(observed+decisions+"""
                , material as (
                    select ch.id,cp.platform,count(v.id) filter(where v.enabled) as files,
                        count(v.id) filter(where v.enabled and count_slots.n>0) as used,
                        coalesce(sum(3-count_slots.n) filter(where v.enabled),0) as available
                    from brand_character ch join campaign_platform cp on cp.campaign_id=ch.campaign_id
                    left join brand_delivery v on v.character_id=ch.id and v.delivery_key is not null
                        and (v.allowed_platforms is null or cp.platform=any(v.allowed_platforms))
                    left join lateral (select count(*) n from brand_slot s where s.video_id=v.id and s.platform=cp.platform) count_slots on true
                    where ch.campaign_id=? group by ch.id,cp.platform
                ), channels as (
                    select id,platform from material
                    union select character_id,platform from placements where platform is not null
                    union select character_id,platform from totals where platform is not null
                )
                select c.id as "characterId",c.platform,coalesce(m.available,0) as "availableSlots",
                       coalesce(m.used,0) as "usedFiles",coalesce(m.files-m.used,0) as "unusedFiles",
                       (select count(*) from brand_profile bp join social_account s on s.id=bp.account_id
                           where bp.character_id=c.id and bp.platform=c.platform and not bp.archived
                           and s.status='ACTIVE' and s.user_id=bp.creator_id and s.external_id=bp.external_id
                           and s.platform=bp.platform) as profiles,
                """+metrics+"""
                from channels c left join material m on m.id=c.id and m.platform=c.platform
                left join placements p on p.character_id=c.id and p.platform=c.platform
                left join totals a on a.character_id=c.id and a.platform=c.platform order by c.id,c.platform
                """,campaign,days,days,campaign,days,days,campaign);
        var leaders=rows(observed+"""
                , ranked as (
                    select character_id as "characterId",platform,video_id as id,title,sum(views) as views,
                        count(*) as posts,count(views) as measured,
                        row_number() over(partition by character_id,platform order by sum(views) desc,video_id) as pos
                    from observed group by character_id,platform,video_id,title having count(views)>0
                ) select * from ranked where pos<=5 order by pos
                """,campaign,days,days);
        for (var platform:platforms) {
            platform.put("topVideos",leaders.stream().filter(l->l.get("characterId").equals(platform.get("characterId"))
                && l.get("platform").equals(platform.get("platform"))).toList());
        }
        var creators=rows(observed+"""
                , ranked as (
                    select p.character_id as "characterId",u.name,sum(p.views) as views,count(*) as posts,
                        count(p.views) as measured,row_number() over(partition by p.character_id
                            order by sum(p.views) desc,count(*) desc,u.id) as pos
                    from observed p join users u on u.id=p.creator_id
                    group by p.character_id,u.id,u.name having count(p.views)>0
                ) select * from ranked where pos<=5 order by pos
                """,campaign,days,days);
        for (var row:out) {
            row.put("platforms",platforms.stream().filter(p->p.get("characterId").equals(row.get("characterId"))).toList());
            row.put("leaders",creators.stream().filter(p->p.get("characterId").equals(row.get("characterId"))).toList());
        }
        return out;
    }
}
