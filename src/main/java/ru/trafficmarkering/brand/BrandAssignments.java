package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.model.campaign.Campaign;
import java.util.*;
import static ru.trafficmarkering.brand.BrandInput.*;

@Component
@RequiredArgsConstructor
public class BrandAssignments {
    private final JdbcTemplate db;
    private final BrandScrapeQuota quota;
    private final BrandQueries queries;
    private final BrandBilling billing;
    private final BrandProfileCheck profiles;
    private final TransactionTemplate transactions;

    void archive(UUID campaign,Long uid,UUID profile) {
        check(db.update("""
                update brand_profile p set archived=true from brand_character ch where ch.id=p.character_id
                 and ch.campaign_id=? and p.creator_id=? and p.id=? and not p.archived
                """,campaign,uid,profile)==1,"Привязка аккаунта недоступна");
    }

    void reconnect(UUID campaign,Long uid,BrandInput a) {
        BrandOwnership.reconnect(db,campaign,uid,a.id("jobId"),platform(a.required("platform",32)),
                a.data().containsKey("accountId") ? a.id("accountId") : null);
    }

    void bind(Campaign c,Long uid,BrandInput a) {
        UUID ch=a.id("characterId"),account=a.id("accountId");
        int count=db.update("""
                insert into brand_profile(id,creator_id,character_id,account_id,platform,external_id,username)
                select ?,s.user_id,ch.id,s.id,s.platform,s.external_id,coalesce(s.username,s.display_name,s.external_id)
                from brand_character ch join campaign_platform cp on cp.campaign_id=ch.campaign_id
                join social_account s on s.platform=cp.platform where ch.campaign_id=? and ch.id=? and ch.enabled
                  and s.id=? and s.user_id=? and s.status='ACTIVE'
                on conflict(platform,external_id) do update set archived=false,account_id=excluded.account_id,username=excluded.username
                where brand_profile.archived and brand_profile.creator_id=excluded.creator_id
                    and brand_profile.character_id=excluded.character_id
                """,UUID.randomUUID(),c.getId(),ch,account,uid);
        check(count==1,"Нужен отдельный подтверждённый аккаунт на выбранной площадке. Проверьте привязки.");
    }

    Map<String,Object> choose(Campaign c,Long uid,BrandInput a,boolean reserve) {
        UUID ch=a.id("characterId");
        if (reserve) {
            // Different campaigns still share the same three outstanding reservations.
            db.queryForObject("select id from users where id=? for update",Long.class,uid);
        }
        check(queries.pending(uid)<3,"Уже есть три брони. Подтвердите публикацию одного ролика.");
        check(queries.blocked(uid)==null,"После трёх пропущенных броней выдача приостановлена на 24 часа");
        var platforms=a.list("platforms",3);
        check(!platforms.isEmpty(),"Выберите хотя бы одну площадку");
        var profiles=new LinkedHashMap<String,UUID>();
        for (String p:platforms) {
            check(c.acceptsPlatform(platform(p)),"Эта площадка недоступна");
            var ids=db.queryForList("""
                    select bp.id from brand_profile bp join social_account s on s.id=bp.account_id
                    join brand_character ch on ch.id=bp.character_id where ch.campaign_id=? and ch.id=? and ch.enabled
                    and bp.creator_id=? and not bp.archived and bp.platform=? and s.status='ACTIVE'
                    and s.user_id=bp.creator_id and s.external_id=bp.external_id and s.platform=bp.platform
                    """,UUID.class,c.getId(),ch,uid,p);
            check(!ids.isEmpty(),"Привяжите к профилю бренда подтверждённый аккаунт на каждой выбранной площадке");
            profiles.put(p,ids.getFirst());
        }
        List<Object> params=new ArrayList<>(List.of(ch,uid));
        String sql="""
                select v.id,v.title,v.preview_key as file_key, v.preview_key,v.preview_attempts,
                       v.preview_due<=now() as due,v.preview_retried,count(*) over() as total from brand_delivery v where v.delivery_key is not null and v.character_id=? and v.enabled
                and not exists (select from brand_task t where t.video_id=v.id and t.creator_id=? and t.status<>'EXPIRED')
                """;
        for (String p:platforms) {
            sql+=" and (v.allowed_platforms is null or ?=any(v.allowed_platforms))";
            params.add(p);
            sql+=" and (select count(*) from brand_slot s where s.video_id=v.id and s.platform=?)<3";
            params.add(p);
        }
        if (reserve) {
            sql+=" and v.id=?";
            params.add(a.id("videoId"));
        }
        params.add(!reserve && a.data().containsKey("offset")?a.number("offset",0,1000000):0);
        var videos=queries.rows(sql+" order by v.created_at desc,v.id limit 4 offset ?",params.toArray());
        if (!reserve) {
            var page=videos.stream().limit(3).toList();
            page.forEach(queries::preview);
            return map("options",page,"hasMore",videos.size()>3,
                    "available",videos.isEmpty()?0:videos.getFirst().get("total"));
        }
        check(!videos.isEmpty(),"Ролик уже занят или недоступен. Обновите варианты.");
        UUID video=a.id("videoId"),task=UUID.randomUUID();
        var terms=queries.terms(c.getId(),uid);
        billing.requireBudget(c,uid,terms.cap(),terms.goal(),terms.bonus());
        db.update("""
                insert into brand_task(id,campaign_id,creator_id,video_id,status,rate,cap,bonus,goal,delay,
                    min_views,max_views,min_seconds,instructions,created_at,expires_at)
                select ?,?,?,?,'RESERVED',coalesce(ch.rate,?),?,?,?,?,?,?,?,ch.instructions,now(),now()+interval '24 hours'
                from brand_character ch where ch.id=?
                """,task,c.getId(),uid,video,c.getRatePerThousandKopecks(),terms.cap(),terms.bonus(),terms.goal(),
                terms.delay(),c.getMinPaidViews(),c.getMaxPaidViews(),c.getMinVideoSeconds(),ch);
        profiles.forEach((platform,profile)->check(db.update("""
                insert into brand_slot(task_id,video_id,platform,profile_id,slot)
                select ?,?,?,?,n from generate_series(1,3) n where not exists
                (select from brand_slot s where s.video_id=? and s.platform=? and s.slot=n)
                order by n limit 1
                """,task,video,platform,profile,video,platform)==1,"Выбраны все места на площадке"));
        return null;
    }


    @Scheduled(fixedDelay=60000)
    public void expire() {
        var due=transactions.execute(tx->{
            db.update("""
                    update brand_task t set status='CLOSED' where t.status='PUBLISHED' and t.expires_at<=now()
                    and not exists(select from brand_post p where p.task_id=t.id and
                            (not p.verified or p.published_at+interval '168 hours'>now()))
                    and not exists(select from brand_quote q where q.task_id=t.id and (q.expires_at>now() or q.reconfirm_amount))
                    """);
            db.update("update brand_task set status='INSPECTION' where status='RESERVED' and expires_at<=now()");
            // Advance deadlines, but do not consume the remaining attempts during a known outage.
            if (quota.paused()) return List.<UUID>of();
            // A lease bounds retries even when the process dies during inspection.
            return db.queryForList("""
                    with due as (select t.id from brand_task t where t.expires_at<=now()
                      and t.status<>'EXPIRED' and t.inspection_attempts<3
                      and (t.inspect_after is null or t.inspect_after<=now())
                      and exists(select from brand_slot s where s.task_id=t.id and
                         not exists(select from brand_post p where p.task_id=t.id and p.platform=s.platform))
                      order by t.expires_at limit 30 for update skip locked)
                    update brand_task t set inspection_attempts=inspection_attempts+1,
                        inspect_after=now()+interval '15 minutes' from due where t.id=due.id returning t.id
                    """,UUID.class);
        });
        if (due==null) return;
        for (UUID id:due) {
            boolean absent=!quota.paused() && profiles.confirmedAbsent(id);
            transactions.executeWithoutResult(tx->finishInspection(id,absent,null,"Проверка площадок"));
        }
    }

    void recheck(UUID job,long actor,String reason) {
        finishInspection(job,!quota.paused() && profiles.confirmedAbsent(job),actor,reason);
    }

    private void finishInspection(UUID id,boolean absent,Long actor,String reason) {
        var jobs=db.queryForList("""
                select creator_id,status from brand_task t where t.id=? and t.status<>'EXPIRED'
                and t.expires_at<=now() and exists(select from brand_slot s where s.task_id=t.id and
                  not exists(select from brand_post p where p.task_id=t.id and p.platform=s.platform))
                for update
                """,id);
        if (jobs.isEmpty()) return;
        db.update("insert into brand_review_event(task_id,actor_id,outcome,reason) values(?,?,?,?)",
                id,actor,absent?"ABSENCE_VERIFIED":"UNRESOLVED",reason);
        if (!absent) return;
        db.update("""
                delete from brand_slot s where s.task_id=? and not exists
                 (select from brand_post p where p.task_id=s.task_id and p.platform=s.platform)
                """,id);
        if (db.update("""
                update brand_task set status='EXPIRED' where id=? and status='INSPECTION'
                and not exists(select from brand_post where task_id=?)
                """,id,id)==0) return;
        db.update("""
                insert into brand_penalty(creator_id,misses) values(?,1)
                on conflict(creator_id) do update set misses=(brand_penalty.misses+1)%3,
                blocked_until=case when brand_penalty.misses=2 then now()+interval '24 hours' else brand_penalty.blocked_until end
                """,jobs.getFirst().get("creator_id"));
    }
}
