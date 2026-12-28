package ru.trafficmarkering.brand;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.service.http.ShortLinkResolver;
import ru.trafficmarkering.service.scrape.*;
import ru.trafficmarkering.util.VideoUrls;
import java.net.URI;
import java.sql.Timestamp;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.util.PayoutCalculator;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import static ru.trafficmarkering.brand.BrandInput.*;

@Component
@RequiredArgsConstructor
class BrandPublications {
    private final JdbcTemplate db;
    private final BrandScrapeQuota quota;
    private final BrandBilling billing;
    private final ScrapeCreatorsApi api;
    private final ShortLinkResolver resolver;
    private final BrandMedia media;
    private final EntityManager em;
    private final TransactionTemplate transactions;

    private static final Pattern REEL=Pattern.compile("^/(?:[A-Za-z0-9._]+/)?(?:reels?|p)/([A-Za-z0-9_-]+)/?$");

    String canonical(Platform p,String link) {
        check(link.startsWith("https://") && VideoUrls.detectPlatform(link)==p,"Укажите HTTPS-ссылку на ролик выбранной площадки");
        if (p==Platform.TIKTOK && VideoUrls.tiktokVideoId(link)==null) link=resolver.resolve(link);
        check(link.startsWith("https://") && VideoUrls.detectPlatform(link)==p,"Пришлите полную ссылку на ролик");
        URI uri=URI.create(link);
        check(uri.getUserInfo()==null && uri.getPort()==-1,"Проверьте ссылку");
        if (p==Platform.INSTAGRAM) {
            var match=REEL.matcher(uri.getPath());
            check(match.matches(),"Пришлите ссылку на Reel");
            return "https://www.instagram.com/reel/"+match.group(1)+"/";
        }
        if (p==Platform.YOUTUBE_SHORTS) {
            String id=VideoUrls.youtubeVideoId(link);
            check(id!=null,"Пришлите ссылку на YouTube Shorts");
            return "https://www.youtube.com/shorts/"+id;
        }
        check(uri.getPath().matches("/@[A-Za-z0-9_.-]+/video/[0-9]{6,32}/?"),"Пришлите полную ссылку на ролик TikTok");
        return "https://www.tiktok.com"+uri.getPath();
    }

    private Map<String,Object> task(UUID campaign,Long uid,UUID job,Platform p) {
        var row=registeredTask(campaign,uid,job,p);
        BrandOwnership.require(db,campaign,uid,job,p);
        return row;
    }

    // A moderator can attest the registered post even when its social link has since disappeared.
    private Map<String,Object> registeredTask(UUID campaign,Long uid,UUID job,Platform p) {
        var rows=db.queryForList("""
                select t.*,bp.external_id,bp.username,s.status as linked,s.user_id,s.external_id as account_external,
                    post.published_at,post.url,post.verified,post.video_key,s.platform as linked_platform
                from brand_task t join brand_slot sl on sl.task_id=t.id join brand_profile bp on bp.id=sl.profile_id
                left join social_account s on s.id=bp.account_id
                left join brand_post post on post.task_id=t.id and post.platform=sl.platform
                where t.campaign_id=? and t.creator_id=? and t.id=? and sl.platform=? for update of t
                """,campaign,uid,job,p.name());
        check(!rows.isEmpty(),"Бронь на этой площадке не найдена");
        return rows.getFirst();
    }

    private ScrapeVideo scrape(Platform platform,String url,Map<String,Object> task) {
        ScrapeVideo video;
        try {
            video=quota.lookup(()->api.video(platform,url));
        } catch (ScrapeCreatorsException e) {
            if (e.status()==402) throw new IllegalArgumentException(
                    "Проверка приостановлена из-за лимита источника. Сохраните ссылку и повторите после восстановления. Срок публикации прежний.");
            if (e.badInput()) throw new IllegalArgumentException("Проверьте ссылку и доступность видео");
            return null;
        }
        if (video!=null) check(task.get("external_id").equals(video.authorId()),
                "Ролик опубликован с другого аккаунта");
        return video;
    }

    void publish(Campaign c,Long uid,BrandInput a) {
        UUID job=a.id("jobId");
        Platform p=platform(a.required("platform",32));
        var t=task(c.getId(),uid,job,p);
        check(t.get("selected_platform")==null,"Ссылка для расчёта уже выбрана");
        Instant now=Instant.now();
        check(Set.of("INSPECTION","PUBLISHED").contains(t.get("status")) ||
                ("RESERVED".equals(t.get("status")) && now.isBefore(time(t,"expires_at"))),
                "Срок публикации истёк или ролик уже подан");

        String url=canonical(p,a.required("url",2048));
        String key=VideoUrls.videoKey(p,url);
        if (key.equals(t.get("video_key"))) return;
        check(t.get("url")==null,"На этой площадке ссылка уже зарегистрирована");
        check(!Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from brand_post where video_key=?) or
                  exists(select from application where video_key=? and status<>'REJECTED')
                """,Boolean.class,key,key)),"Эта публикация уже использована");
        var video=scrape(p,url,t);
        check(video!=null && video.publishedAt()!=null,"Площадка пока не вернула дату и автора видео. Повторите проверку позже.");
        Instant posted=video.publishedAt();
        check(!posted.isBefore(time(t,"created_at").truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
                && !posted.isAfter(now) && posted.isBefore(time(t,"expires_at")),"Ролик должен быть опубликован во время брони");
        if (t.get("min_seconds") instanceof Integer min && video.duration()!=null)
            check(video.duration().getSeconds()>=min,"Ролик короче минимальной длительности");
        // An author and a timestamp do not prove this is the assigned original.
        db.update("""
                insert into brand_post(task_id,platform,url,video_key,published_at,views,verified,registered_at)
                values(?,?,?,?,?,?,false,?)
                """,job,p.name(),url,key,Timestamp.from(posted),video.views(),Timestamp.from(now));
    }


    private long amount(Map<String,Object> task,long uid,long views) {
        long paid=billing.payableViews(uid,views);
        if (task.get("min_views") instanceof Long min) check(paid>=min,"Не достигнут минимум просмотров для подачи");
        if (task.get("max_views") instanceof Long max) paid=Math.min(max,paid);
        return PayoutCalculator.accrual(paid,(Long)task.get("rate"),(Long)task.get("cap"));
    }

    static class ChangedQuote extends IllegalArgumentException {
        ChangedQuote() { super("Сумма изменилась. Обновите расчёт и подтвердите заново"); }
    }

    private static boolean selectable(Map<String,Object> row) {
        return row.get("url")!=null && row.get("selected_platform")==null
                && Set.of("RESERVED","INSPECTION","PUBLISHED").contains(row.get("status"));
    }

    private Map<String,Object> unavailable(UUID id) {
        db.update("update brand_quote set measuring_until=null where id=?",id);
        return quoteView(id);
    }

    private Map<String,Object> quoteView(UUID id) {
        var rows=db.queryForList("select *,measuring_until>clock_timestamp() as pending from brand_quote where id=?",id);
        check(!rows.isEmpty(),"Расчёт изменился. Обновите задание");
        var row=rows.getFirst();
        boolean pending=Boolean.TRUE.equals(row.get("pending"));
        boolean failed=!pending && row.get("views")==null;
        return map("quoteId",id.toString(),"views",row.get("views"),"amount",row.get("amount"),
                "state",pending?"PENDING":failed?"UNAVAILABLE":"READY","unavailable",failed,"capturedAt",time(row,"captured_at").toString(),
                "expiresAt",time(row,"expires_at").toString());
    }

    // Commit the precise request time before calling the external source. A crashed
    // worker leaves an unavailable quote, never a later snapshot backdated to this call.
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public Map<String,Object> quote(Campaign c, User u, BrandInput a) {
        UUID job=a.id("jobId"), id=UUID.randomUUID();
        Platform p=platform(a.required("platform",32));
        var t=transactions.execute(tx->{
            var row=task(c.getId(),u.getId(),job,p);
            check(selectable(row),"Сначала зарегистрируйте ссылку. Выбрать для оплаты можно один раз.");
            var existing=db.queryForList("""
                    select id from brand_quote where task_id=? and platform=? and expires_at>clock_timestamp()
                    """,UUID.class,job,p.name());
            if (!existing.isEmpty()) return quoteView(existing.getFirst());
            Instant at=Instant.now(),post=time(row,"published_at");
            check(!at.isBefore(post.plus(Duration.ofHours((int)row.get("delay"))))
                    && at.isBefore(post.plus(Duration.ofHours(168))),"Сейчас фиксация недоступна. Проверьте сроки подачи.");
            db.update("""
                    insert into brand_quote(task_id,platform,id,captured_at,expires_at,measuring_until)
                    values(?,?,?,?,?,clock_timestamp()+interval '45 seconds')
                    on conflict(task_id,platform) do update set id=excluded.id,captured_at=excluded.captured_at,
                    expires_at=excluded.expires_at,measuring_until=excluded.measuring_until,views=null,amount=null,likes=null,comments=null,shares=null,saves=null
                    """,job,p.name(),id,Timestamp.from(at),Timestamp.from(at.plusSeconds(300)));
            return row;
        });
        if (t.containsKey("quoteId")) return t;
        ScrapeVideo snapshot;
        try {
            snapshot=quota.lookup(()->api.video(p,(String)t.get("url")));
        } catch (ScrapeCreatorsException unavailable) {
            return unavailable(id);
        }
        Instant deadline=time(t,"published_at").plus(Duration.ofHours(168));
        if (snapshot==null || snapshot.views()==null || !Instant.now().isBefore(deadline)) return unavailable(id);
        long value;
        try {
            check(t.get("external_id").equals(snapshot.authorId()),"Площадка не подтвердила ID автора");
            value=amount(t,u.getId(),snapshot.views());
        } catch (IllegalArgumentException e) {
            db.update("delete from brand_quote where id=?",id);
            throw e;
        }
        return transactions.execute(tx->{
            var locked=task(c.getId(),u.getId(),job,p);
            check(selectable(locked),"Выбор уже зафиксирован");
            check(db.update("""
                    update brand_quote set measuring_until=null,views=?,amount=?,likes=?,comments=?,shares=?,saves=?,expires_at=least(expires_at,?)
                    where id=? and expires_at>clock_timestamp() and measuring_until>clock_timestamp()
                    """,snapshot.views(),value,snapshot.likes(),snapshot.comments(),snapshot.shares(),snapshot.saves(),
                    Timestamp.from(deadline),id)==1,"Обновите предварительный расчёт");
            return quoteView(id);
        });
    }

    Map<String,Object> recording(Campaign c,User u,BrandInput a) {
        UUID job=a.id("jobId");
        Platform p=platform(a.required("platform",32));
        check(task(c.getId(),u.getId(),job,p).get("eligibility_hold")==null,"Условия подачи проверяет администратор");
        return media.recording(job,u.getId(),p.name(),a);
    }

    void pay(Campaign c,User u,BrandInput a) {
        UUID job=a.id("jobId");
        Platform p=platform(a.required("platform",32));
        var t=task(c.getId(),u.getId(),job,p);
        check(t.get("eligibility_hold")==null,"Условия подачи проверяет администратор");
        boolean review="REVIEW".equals(t.get("status"));
        check(selectable(t) || (review && Boolean.TRUE.equals(t.get("verified"))),
                "Выбор уже сделан или ссылка недоступна.");
        check(!review || p.name().equals(t.get("selected_platform")),"Для проверки уже выбрана другая площадка");
        String url=(String)t.get("url");
        Instant posted=time(t,"published_at"),at;
        long views;
        String recording=null;
        ScrapeVideo snapshot=null;
        if (review) {
            at=time(t,"captured_at");
            views=a.number("claimedViews",0,100000000000L);
            check(t.get("manual_claimed_views")==null || Long.valueOf(views).equals(t.get("manual_claimed_views")),
                    "Укажите прежнее число просмотров на момент запроса");
            recording=media.verifyRecording(a.required("recordingKey",512),job,u.getId(),p.name());
            String issue=billing.eligibilityHold(u.getId(),views,(Long)t.get("min_views"));
            if (issue!=null) {
                db.update("update brand_task set manual_claimed_views=? where id=?",views,job);
                preserveHold(t,issue,recording);
                return;
            }
        } else {
            var quotes=db.queryForList("""
                    select * from brand_quote where id=? and task_id=? and platform=? and expires_at>clock_timestamp()
                    and (measuring_until is null or measuring_until<=clock_timestamp())
                    for update
                    """,a.id("quoteId"),job,p.name());
            check(!quotes.isEmpty(),"Обновите предварительный расчёт и подтвердите сумму");
            var q=quotes.getFirst();
            at=time(q,"captured_at");
            if (q.get("views") instanceof Long measured) {
                long current=amount(t,u.getId(),measured);
                if (current!=(Long)q.get("amount")) {
                    db.update("update brand_quote set id=?,amount=? where id=?",UUID.randomUUID(),current,q.get("id"));
                    // This is the only non-rollback exception. No allocation, application or payment yet.
                    throw new ChangedQuote();
                }
            }
            if (!Boolean.TRUE.equals(t.get("verified"))) {
                db.update("""
                        update brand_task set awaiting_match=true,captured_at=?,selected_platform=?,views=?
                        where id=?
                        """,Timestamp.from(at),p.name(),q.get("views"),job);
                db.update("""
                        insert into brand_review_event(task_id,platform,video_key,actor_id,outcome,reason)
                        values(?,?,?,?,'AWAITING_MATCH',?)
                        """,job,p.name(),t.get("video_key"),u.getId(),
                        q.get("views")==null?"Ожидается подтверждение статистики":"Зафиксирован замер до сверки оригинала");
                return;
            }
            if (q.get("views")==null) {
                db.update("update brand_task set status='REVIEW',captured_at=?,selected_platform=? where id=?",
                        Timestamp.from(at),p.name(),job);
                db.update("""
                        insert into brand_review_event(task_id,platform,video_key,actor_id,outcome,reason)
                        values(?,?,?,?,'MEASUREMENT_FAILED','Нет подтверждённого замера на момент запроса')
                        """,job,p.name(),t.get("video_key"),u.getId());
                return;
            }
            views=(Long)q.get("views");
            snapshot=new ScrapeVideo((String)t.get("external_id"),(String)t.get("username"),views,
                    (Long)q.get("likes"),(Long)q.get("comments"),(Long)q.get("shares"),(Long)q.get("saves"),posted);
        }
        submit(c,u,job,url,p,posted,views,at,snapshot,recording);
    }

    // The original choice and capture are irrevocable. Never offer a fresh measurement here.
    void reconfirm(Campaign campaign,User user,BrandInput a) {
        UUID job=a.id("jobId");
        Platform p=platform(a.required("platform",32));
        var row=registeredTask(campaign.getId(),user.getId(),job,p);
        check("PUBLISHED".equals(row.get("status")) && Boolean.TRUE.equals(row.get("verified"))
                && p.name().equals(row.get("selected_platform")) && Boolean.FALSE.equals(row.get("awaiting_match")),
                "Задание не ожидает подтверждения суммы");
        var selected=db.queryForList("""
                select * from brand_quote where task_id=? and platform=? and reconfirm_amount
                   and captured_at=? and views=? for update
                """,job,p.name(),row.get("captured_at"),row.get("views"));
        check(selected.size()==1,"Обновите задание");
        var q=selected.getFirst();
        if (!a.id("quoteId").equals(q.get("id"))) throw new ChangedQuote();
        if (holdIfNeeded(row,q)) return;
        long current=amount(row,user.getId(),(Long)q.get("views"));
        if (current!=(Long)q.get("amount")) {
            db.update("update brand_quote set amount=?,id=? where id=?",current,UUID.randomUUID(),q.get("id"));
            throw new ChangedQuote();
        }
        db.update("""
                insert into brand_review_event(task_id,platform,video_key,actor_id,outcome,reason)
                values(?,?,?,?,'TOTAL_CONFIRMED',?)
                """,job,p.name(),row.get("video_key"),user.getId(),"Подтверждена сумма в центах "+current);
        submitSnapshot(campaign,user,job,p,row,q);
    }

    // This is a previously confirmed choice. Never re-scrape after the window.
    void matched(Campaign c,User u,UUID job,Platform p) {
        var row=registeredTask(c.getId(),u.getId(),job,p);
        if (!Boolean.TRUE.equals(row.get("awaiting_match")) || !p.name().equals(row.get("selected_platform"))) return;
        var q=db.queryForMap("select * from brand_quote where task_id=? and platform=? and captured_at=?",
                job,p.name(),row.get("captured_at"));
        if (q.get("views")==null && !connected(row)) {
            preserveHold(row,"OWNERSHIP",null);
            return;
        }
        if (q.get("views")==null) {
            db.update("update brand_task set status='REVIEW',awaiting_match=false where id=?",job);
            db.update("""
                    insert into brand_review_event(task_id,platform,video_key,outcome,reason)
                    values(?,?,?,'MEASUREMENT_FAILED','Нужна запись статистики на момент запроса')
                    """,job,p.name(),row.get("video_key"));
            return;
        }
        long views=(Long)q.get("views");
        if (holdIfNeeded(row,q)) return;
        long current=amount(row,u.getId(),views);
        if (current!=(Long)q.get("amount")) {
            db.update("update brand_quote set reconfirm_amount=true,amount=?,id=? where id=?",current,UUID.randomUUID(),q.get("id"));
            db.update("update brand_task set awaiting_match=false where id=?",job);
            db.update("""
                    insert into brand_review_event(task_id,platform,video_key,outcome,reason)
                    values(?,?,?,'RECONFIRM','Лимит изменился после подачи. Требуется подтверждение суммы')
                    """,job,p.name(),row.get("video_key"));
            return;
        }
        submitSnapshot(c,u,job,p,row,q);
    }

    private boolean connected(Map<String,Object> row) {
        return BrandOwnership.connected(db,(UUID)row.get("campaign_id"),(Long)row.get("creator_id"),
                (UUID)row.get("id"),platform((String)row.get("selected_platform")));
    }

    private String obstacle(Map<String,Object> row,Long views) {
        if (!connected(row)) return "OWNERSHIP";
        return views==null?null:billing.eligibilityHold((Long)row.get("creator_id"),views,(Long)row.get("min_views"));
    }

    private void preserveHold(Map<String,Object> row,String issue,String recording) {
        String reason=switch(issue) {
            case "BLOCKED" -> "Приём работ ограничен антифродом. Время запроса сохранено";
            case "OWNERSHIP" -> "Нужно восстановить связь с исходным аккаунтом. Время запроса сохранено";
            default -> "Оплачиваемых просмотров меньше минимума выдачи "+row.get("min_views")+". Время запроса сохранено";
        };
        db.update("""
                update brand_task set status='REVIEW',awaiting_match=false,eligibility_hold=?,
                    manual_hold_id=?,manual_recording=? where id=?
                """,issue,UUID.randomUUID(),recording,row.get("id"));
        db.update("""
                insert into brand_review_event(task_id,platform,video_key,outcome,reason,proof_version,manual_claimed_views)
                select t.id,t.selected_platform,?,'ELIGIBILITY',?,r.proof_version,t.manual_claimed_views
                from brand_task t left join brand_recording r on r.frozen_key=t.manual_recording where t.id=?
                """,row.get("video_key"),reason,row.get("id"));
    }

    private boolean holdIfNeeded(Map<String,Object> row,Map<String,Object> quote) {
        String issue=obstacle(row,(Long)quote.get("views"));
        if (issue==null) return false;
        db.update("update brand_quote set reconfirm_amount=false,id=? where id=?",UUID.randomUUID(),quote.get("id"));
        preserveHold(row,issue,null);
        return true;
    }

    private void verifyMinimumDecision(Map<String,Object> row,BrandInput a) {
        check(a.flag("originalSource",false),"Подтвердите проверку архивного источника");
        Instant at;
        try { at=Instant.parse(a.required("observedAt",50)); }
        catch(java.time.format.DateTimeParseException e) { throw new IllegalArgumentException("Проверьте время архивного замера"); }
        check(at.getEpochSecond()==time(row,"captured_at").getEpochSecond()
                && Long.valueOf(a.number("observedViews",0,100000000000L)).equals(row.get("manual_claimed_views")),
                "Дата или просмотры отличаются от исходного запроса. Запросите корректное доказательство");
    }

    // Only a captured provider value may produce a new price. Manual claims always go to separate proof review.
    String reassess(Campaign campaign,User author,UUID job,String platform,BrandInput a,String action) {
        var rows=db.queryForList("""
                select t.*,p.video_key,p.url,p.published_at,r.proof_version from brand_task t
                join brand_post p on p.task_id=t.id left join brand_recording r on r.frozen_key=t.manual_recording
                    and r.task_id=t.id and r.creator_id=t.creator_id and r.platform=t.selected_platform
                    and r.video_key=p.video_key and r.captured_at=t.captured_at
                where t.id=? and t.status='REVIEW' and t.application_id is null and t.eligibility_hold=?
                  and t.selected_platform=? and p.platform=t.selected_platform and p.verified for update of t
                """,job,a.required("eligibilityHold",24),platform);
        check(rows.size()==1,"Обновите список проверок");
        var row=rows.getFirst();
        var quotes=db.queryForList("""
                select * from brand_quote where task_id=? and platform=? and views is not distinct from ?::bigint and captured_at=?
                for update
                """,job,platform,row.get("views"),row.get("captured_at"));
        Map<String,Object> q=quotes.isEmpty()?Map.of():quotes.getFirst();
        Object version=row.get("manual_hold_id")==null?q.get("id"):row.get("manual_hold_id");
        check(a.id("quoteId").equals(version) && (row.get("views")==null || !q.isEmpty()),"Замер изменился. Обновите список");
        var recording=(String)row.get("manual_recording");
        var claim=(Long)row.get("manual_claimed_views");
        if (recording!=null) check(claim!=null && a.id("proofVersion").equals(row.get("proof_version")),
                "Обновите версию доказательства");
        if ("RETURN_PROOF".equals(action)) {
            check(recording!=null && connected(row),"Сначала восстановите связь с аккаунтом");
            db.update("""
                    update brand_recording set expires_at=clock_timestamp()
                    where task_id=? and platform=? and captured_at=? and frozen_key is null and expires_at>clock_timestamp()
                    """,job,platform,row.get("captured_at"));
            db.update("update brand_task set eligibility_hold=null,manual_hold_id=null,manual_recording=null where id=?",job);
            return action;
        }
        Long measured=(Long)row.get("views");
        String current=obstacle(row,measured==null?claim:measured);
        if ("DECLINE_ELIGIBILITY".equals(action)) {
            check(a.flag("confirmed",false) && row.get("eligibility_hold").equals(current)
                    && !"OWNERSHIP".equals(current),"Проверьте ограничение. Отвязка аккаунта не доказывает нарушение");
            if ("BELOW_MIN".equals(current) && measured==null) {
                check(recording!=null,"Нужна запись исходного замера");
                verifyMinimumDecision(row,a);
            }
            db.update("update brand_task set status='REJECTED',eligibility_hold=null,manual_hold_id=null,manual_recording=null where id=?",job);
            return action;
        }
        if (current!=null) {
            preserveHold(row,current,recording);
            return "HELD";
        }
        db.update("update brand_task set eligibility_hold=null,manual_hold_id=null,manual_recording=null where id=?",job);
        if (measured==null) {
            if (recording!=null) submit(campaign,author,job,(String)row.get("url"),platform(platform),
                    time(row,"published_at"),claim,time(row,"captured_at"),null,recording);
            return "RESTORED";
        }
        db.update("update brand_quote set amount=?,reconfirm_amount=true,id=? where id=?",
                amount(row,author.getId(),measured),UUID.randomUUID(),q.get("id"));
        db.update("update brand_task set status='PUBLISHED' where id=?",job);
        return "RESTORED";
    }

    private void submitSnapshot(Campaign c,User u,UUID job,Platform p,Map<String,Object> row,Map<String,Object> q) {
        long views=(Long)q.get("views");
        db.update("update brand_quote set reconfirm_amount=false where id=? and reconfirm_amount",q.get("id"));
        Instant posted=time(row,"published_at");
        var snapshot=new ScrapeVideo((String)row.get("external_id"),(String)row.get("username"),views,
                (Long)q.get("likes"),(Long)q.get("comments"),(Long)q.get("shares"),(Long)q.get("saves"),posted);
        submit(c,u,job,(String)row.get("url"),p,posted,views,time(q,"captured_at"),snapshot,null);
    }

    private void submit(Campaign c,User u,UUID job,String url,Platform p,Instant posted,long views,Instant at,
                        ScrapeVideo snapshot,String recording) {
        var application=billing.submit(c,u,job,url,p,posted,views,at,snapshot);
        if (recording!=null) application.setStatsRecordingKey(recording);
        em.flush();
        db.update("""
                update brand_task set status='SUBMITTED',awaiting_match=false,application_id=?,selected_platform=?,views=?,captured_at=? where id=?
                """,application.getId(),p.name(),views,Timestamp.from(at),job);
        if (snapshot!=null) db.update("update brand_post set views=? where task_id=? and platform=?",views,job,p.name());
    }

    private static Instant time(Map<String,Object> row,String key) {
        return ((Timestamp)row.get(key)).toInstant();
    }
}
