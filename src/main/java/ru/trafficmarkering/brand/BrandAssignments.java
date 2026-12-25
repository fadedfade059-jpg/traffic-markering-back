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
                select v.id,v.title,v.preview_key as file_key from brand_video v where v.character_id=? and v.enabled
                and not exists (select from brand_task t where t.video_id=v.id and t.creator_id=? and t.status<>'EXPIRED')
                """;
        for (String p:platforms) {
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
            return map("options",page,"hasMore",videos.size()>3);
        }
        check(!videos.isEmpty(),"Ролик уже занят или недоступен. Обновите варианты.");
        UUID video=a.id("videoId"),task=UUID.randomUUID();
        var terms=queries.terms(c.getId(),uid);
        billing.requireBudget(c,uid,terms.cap(),terms.goal(),terms.bonus());
        db.update("""
                insert into brand_task(id,campaign_id,creator_id,video_id,status,rate,cap,bonus,goal,delay,
                    min_views,max_views,min_seconds,created_at,expires_at)
                select ?,?,?,?,'RESERVED',coalesce(ch.rate,?),?,?,?,?,?,?,?,now(),now()+interval '24 hours'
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
        // Keep external profile calls outside database transactions. A failed
        // or interrupted inspection leaves both the assignment and money held.
        var due=transactions.execute(tx->{
            db.update("""
                    update brand_task t set status='CLOSED' where t.status='PUBLISHED' and t.expires_at<=now()
                    and not exists(select from brand_post p where p.task_id=t.id and p.published_at+interval '168 hours'>now())
                    """);
            db.update("""
                    delete from brand_slot s using brand_task t where t.id=s.task_id and t.expires_at<=now()
                     and t.status not in ('RESERVED','INSPECTION')
                     and not exists(select from brand_post p where p.task_id=s.task_id and p.platform=s.platform)
                    """);
            return db.queryForList("""
                    update brand_task set status='INSPECTION' where status='RESERVED' and expires_at<=now()
                    returning id
                    """,UUID.class);
        });
        if (due==null) return;
        for (UUID id:due) {
            if (!profiles.confirmedAbsent(id)) continue;
            transactions.executeWithoutResult(tx->{
                var users=db.queryForList("""
                        update brand_task set status='EXPIRED' where id=? and status='INSPECTION'
                        and not exists (select from brand_post where task_id=?) returning creator_id
                        """,Long.class,id,id);
                if (users.isEmpty()) return;
                db.update("delete from brand_slot where task_id=?",id);
                db.update("""
                        insert into brand_penalty(creator_id,misses) values(?,1)
                        on conflict(creator_id) do update set misses=(brand_penalty.misses+1)%3,
                        blocked_until=case when brand_penalty.misses=2 then now()+interval '24 hours' else brand_penalty.blocked_until end
                        """,users.getFirst());
            });
        }
    }
}
