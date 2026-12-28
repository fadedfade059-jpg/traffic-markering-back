package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.storage.FileStorage;
import java.util.*;
import static ru.trafficmarkering.brand.BrandInput.*;

/** Only independent staff can compare an original with a post. An absent post
 * requires positive source evidence even after an administrative recheck. */
@Service
@RequiredArgsConstructor
class BrandReviews {
    private final UserRepository users;
    private final BrandQueries queries;
    private final FileStorage storage;
    private final BrandAssignments assignments;
    private final JdbcTemplate db;
    private final ru.trafficmarkering.repository.GetterCampaign campaigns;
    private final BrandPublications publications;

    private void authorize(Long actor) {
        check(users.findById(actor).filter(u->u.getRole().isAdmin()).isPresent(),"Требуется роль администратора");
    }

    @Transactional(readOnly=true)
    public List<Map<String,Object>> list(Long actor,int offset) {
        authorize(actor);
        var rows=queries.rows("""
                select t.id,t.status,t.captured_at as "capturedAt",t.expires_at as "expiresAt",
                  v.title,v.delivery_key as file_key,bp.username,s.platform,p.url,p.video_key as "videoKey",
                  p.published_at as "publishedAt",p.registered_at as "registeredAt",
                  (select coalesce(max(e.id),0) from brand_review_event e where e.task_id=t.id
                        and (e.platform is null or e.platform=s.platform)) as "reviewId",
                  t.eligibility_hold as "eligibilityHold",t.creator_id as "creatorId",t.min_views as "minViews",
                  t.views,coalesce(t.manual_hold_id,q.id) as "quoteId", t.proof_issue as "proofIssue",
                  r.proof_version as "proofVersion",r.frozen_key as manual_file,
                  case when r.frozen_key is not null then t.manual_claimed_views end as "claimedViews",
                  case when cp.needs_replacement then 'EVIDENCE'
                       when t.eligibility_hold is not null and t.selected_platform=s.platform then 'ELIGIBILITY'
                       when p.verified=false then 'COMPARE' when p.task_id is null then 'ABSENCE'
                       else 'MEASUREMENT' end as kind,
                  case when cp.needs_replacement then coalesce(t.proof_issue,'Нужна исходная архивная запись на момент замера')
                    when t.eligibility_hold is not null and t.selected_platform=s.platform then
                     (select e.reason from brand_review_event e where e.task_id=t.id and e.outcome='ELIGIBILITY' order by e.id desc limit 1)
                    when t.status='REVIEW' and t.selected_platform=s.platform then
                    coalesce((select e.reason from brand_review_event e where e.task_id=t.id and e.platform=s.platform
                        and e.outcome in ('MEASUREMENT_FAILED','REQUEST_PROOF','RETURN_PROOF') order by e.id desc limit 1),
                        'Нет подтверждённого замера на момент запроса')
                  else (select e.reason from brand_review_event e where e.task_id=t.id and
                    (e.platform is null or e.platform=s.platform) order by e.id desc limit 1) end as reason
                from brand_task t join campaign c on c.id=t.campaign_id join brand_delivery v on v.id=t.video_id
                join brand_slot s on s.task_id=t.id join brand_profile bp on bp.id=s.profile_id
                left join brand_post p on p.task_id=s.task_id and p.platform=s.platform
                left join brand_current_proof cp on cp.task_id=t.id and t.selected_platform=s.platform
                left join brand_recording r on r.frozen_key=t.manual_recording and r.platform=s.platform
                    and r.task_id=t.id and r.creator_id=t.creator_id and r.video_key=p.video_key and r.captured_at=t.captured_at
                left join brand_quote q on q.task_id=t.id and q.platform=s.platform and q.captured_at=t.captured_at
                where t.creator_id<>? and c.customer_id<>? and (cp.needs_replacement or not p.verified
                    or (t.expires_at<=now() and p.task_id is null)
                    or (t.status='REVIEW' and t.selected_platform=s.platform))
                order by t.created_at,t.id,s.platform limit 30 offset ?
                """,actor,actor,offset);
        rows.forEach(r->{
            String manual=(String)r.remove("manual_file");
            if (manual!=null) r.put("manualProofUrl",storage.presignedUrl(manual));
            String file=(String)r.remove("file_key");
            r.put("originalUrl",file==null?null:storage.presignedUrl(file));
        });
        return rows;
    }

    @Transactional
    public Map<String,Object> decide(Long actor,UUID job,BrandInput a) {
        authorize(actor);
        String p=platform(a.required("platform",32)).name();
        String action=a.required("decision",32),reason=a.required("reason",1000);
        var ids=db.queryForList("select campaign_id from brand_task where id=?",UUID.class,job);
        check(!ids.isEmpty(),"Задание не найдено");
        var campaign=campaigns.getByIdForUpdate(ids.getFirst()).orElseThrow();
        var rows=db.queryForList("""
                select t.status,t.creator_id,t.application_id,t.eligibility_hold,t.manual_claimed_views,t.awaiting_match,t.selected_platform,t.expires_at<=clock_timestamp() as expired,b.video_key,b.verified
                from brand_task t join campaign c on c.id=t.campaign_id
                join brand_slot s on s.task_id=t.id left join brand_post b on b.task_id=t.id and b.platform=s.platform
                where t.id=? and t.creator_id<>? and c.customer_id<>? and s.platform=? for update of t
                """,job,actor,actor,p);
        check(!rows.isEmpty(),"Проверка недоступна");
        var row=rows.getFirst();
        if (a.data().containsKey("reviewId") && a.number("reviewId",0,Long.MAX_VALUE)!=db.queryForObject("""
                select coalesce(max(id),0) from brand_review_event where task_id=? and (platform is null or platform=?)
                """,Long.class,job,p)) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "Проверка изменилась. Обновите список");
        }
        // Legacy callers cannot distinguish a lost reply from a new decision. An identical
        // unversioned retry returns the last receipt. A fresh reviewId explicitly requests another attempt.
        if (!a.data().containsKey("reviewId") && Set.of("RECHECK","REQUEST_PROOF").contains(action)) {
            String previous="RECHECK".equals(action)?"UNRESOLVED":"REQUEST_PROOF";
            boolean valid="RECHECK".equals(action)?row.get("video_key")==null:
                    "REVIEW".equals(row.get("status")) && row.get("eligibility_hold")==null
                        && p.equals(row.get("selected_platform")) && a.required("videoKey",512).equals(row.get("video_key"));
            if (valid && Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from (select * from brand_review_event where task_id=? and
                      (platform is null or platform=?) order by id desc limit 1) e
                      where e.actor_id=? and e.outcome=? and e.reason=?)
                    """,Boolean.class,job,p,actor,previous,reason))) return map("outcome",previous,"replayed",true);
        }
        if ("RECHECK".equals(action)) {
            check(Boolean.TRUE.equals(row.get("expired")) && row.get("video_key")==null,"Проверка уже выполнена");
            assignments.recheck(job,actor,reason);
            return map("outcome",db.queryForObject("""
                    select case when exists(select from brand_slot where task_id=? and platform=?)
                        then 'UNRESOLVED' else 'ABSENCE_VERIFIED' end
                    """,String.class,job,p));
        }
        String key=a.required("videoKey",512);
        check(key.equals(row.get("video_key")),"Ссылка изменилась. Обновите список");
        if (Set.of("REASSESS","DECLINE_ELIGIBILITY","RETURN_PROOF").contains(action)) {
            action=publications.reassess(campaign,users.findById((Long)row.get("creator_id")).orElseThrow(),job,p,a,action);
        } else if ("INSUFFICIENT_PROOF".equals(action)) {
            check(db.update("""
                    update brand_task t set proof_issue=? from brand_current_proof bp
                    join brand_recording r on r.frozen_key=bp.recording_key
                    where t.id=? and t.id=bp.task_id and t.application_id=bp.application_id
                    and t.status='SUBMITTED' and t.selected_platform=? and r.video_key=? and r.proof_version=?
                    and not bp.needs_replacement and exists(select from application a where a.id=t.application_id and a.status='PENDING')
                    """,reason,job,p,key,a.id("proofVersion"))==1,"Обновите запись и заявку");
            db.update("delete from brand_proof_check where application_id=?",row.get("application_id"));
        } else if ("CONFIRM_PROOF".equals(action)) {
            check("SUBMITTED".equals(row.get("status")) && Boolean.TRUE.equals(row.get("verified"))
                    && p.equals(row.get("selected_platform")),"Проверьте выбранную публикацию");
            check(a.flag("originalSource",false),"Нужна независимая сверка архивного источника на момент замера");
            java.time.Instant at;
            try { at=java.time.Instant.parse(a.required("observedAt",50)); }
            catch(java.time.format.DateTimeParseException ex) { throw new IllegalArgumentException("Укажите время на записи с секундами и зоной"); }
            long views=a.number("observedViews",0,100000000000L);
            check(db.update("""
                    insert into brand_proof_check(application_id,recording_key,snapshot_id,actor_id,observed_at,observed_views)
                    select a.id,r.frozen_key,m.id,?,?,? from brand_task t
                    join application a on a.id=t.application_id and a.brand_task_id=t.id and a.status='PENDING'
                    join application_view_snapshot m on m.id=a.billing_snapshot_id and m.application_id=a.id
                    join brand_current_proof bp on bp.application_id=a.id and bp.snapshot_id=m.id and not bp.needs_replacement
                    join brand_recording r on r.frozen_key=bp.recording_key and r.task_id=t.id and r.proof_version=?
                    where t.id=? and m.source='MANUAL' and m.captured_at=t.captured_at
                      and r.captured_at=m.captured_at and r.video_key=a.video_key and r.creator_id=t.creator_id
                      and r.platform=t.selected_platform and r.video_key=? and m.views=? and t.views=m.views
                      and date_trunc('second',m.captured_at)=date_trunc('second',?::timestamptz)
                    on conflict do nothing
                    """,actor,java.sql.Timestamp.from(at),views,a.id("proofVersion"),job,key,views,java.sql.Timestamp.from(at))==1,
                    "Подтверждение не принято. Сверьте время и просмотры на записи с исходным замером и обновите список");
        } else if ("REQUEST_PROOF".equals(action)) {
            check(row.get("eligibility_hold")==null && "REVIEW".equals(row.get("status")) && p.equals(row.get("selected_platform")),"Заявка уже обработана");
        } else {
            check(Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from brand_task t join brand_delivery v on t.video_id=v.id
                        where t.id=? and v.delivery_key is not null)
                    """,Boolean.class,job)),"Сначала владелец должен подтвердить исходный файл");
            check(Boolean.FALSE.equals(row.get("verified")),"Публикация уже проверена");
            if ("MATCH".equals(action)) {
                db.update("update brand_post set verified=true where task_id=? and platform=?",job,p);
                db.update("update brand_task set status='PUBLISHED' where id=? and status in ('RESERVED','INSPECTION')",job);
                if (Boolean.TRUE.equals(row.get("awaiting_match")) && p.equals(row.get("selected_platform"))) {
                    publications.matched(campaign,users.findById((Long)row.get("creator_id")).orElseThrow(),job,platform(p));
                }
            } else {
                check("MISMATCH".equals(action),"Проверьте решение");
                db.update("""
                        update brand_task set awaiting_match=false,selected_platform=null,captured_at=null,views=null
                        where id=? and awaiting_match and selected_platform=?
                        """,job,p);
                db.update("delete from brand_post where task_id=? and platform=? and not verified",job,p);
                db.update("update brand_task set inspect_after=null,inspection_attempts=0 where id=?",job);
            }
        }
        boolean manual=row.get("manual_claimed_views")!=null && row.get("eligibility_hold")!=null;
        boolean proof="CONFIRM_PROOF".equals(action) || "INSUFFICIENT_PROOF".equals(action) || manual;
        boolean archived="CONFIRM_PROOF".equals(action) || (manual && "DECLINE_ELIGIBILITY".equals(action)
                && "BELOW_MIN".equals(row.get("eligibility_hold")));
        db.update("""
                insert into brand_review_event(task_id,platform,video_key,actor_id,outcome,reason,proof_version,archived_source_verified,manual_claimed_views)
                values(?,?,?,?,?,?,?,?,?)
                """,job,p,key,actor,action,reason,proof?a.id("proofVersion"):null,proof?archived:null,row.get("manual_claimed_views"));
        return map("outcome",action);
    }
}
