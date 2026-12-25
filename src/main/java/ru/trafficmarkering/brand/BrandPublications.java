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
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import static ru.trafficmarkering.brand.BrandInput.*;

@Component
@RequiredArgsConstructor
class BrandPublications {
    private final JdbcTemplate db;
    private final BrandBilling billing;
    private final ScrapeCreatorsApi api;
    private final ShortLinkResolver resolver;
    private final BrandMedia media;
    private final EntityManager em;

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
        var rows=db.queryForList("""
                select t.*,bp.external_id,bp.username,s.status as linked,s.user_id,s.external_id as account_external,
                    post.published_at,post.url
                from brand_task t join brand_slot sl on sl.task_id=t.id join brand_profile bp on bp.id=sl.profile_id
                left join social_account s on s.id=bp.account_id
                left join brand_post post on post.task_id=t.id and post.platform=sl.platform
                where t.campaign_id=? and t.creator_id=? and t.id=? and sl.platform=? for update of t
                """,campaign,uid,job,p.name());
        check(!rows.isEmpty(),"Бронь на этой площадке не найдена");
        var row=rows.getFirst();
        check(uid.equals(row.get("user_id")) && "ACTIVE".equals(row.get("linked"))
                && row.get("external_id").equals(row.get("account_external")),"Подтвердите аккаунт заново");
        return row;
    }

    private ScrapeVideo scrape(Platform platform,String url,Map<String,Object> task) {
        ScrapeVideo video;
        try {
            video=api.video(platform,url);
        } catch (ScrapeCreatorsException e) {
            if (e.badInput()) throw new IllegalArgumentException("Проверьте ссылку и доступность видео");
            return null;
        }
        if (video!=null) check(video.publishedBy((String)task.get("external_id"),(String)task.get("username")),
                "Ролик опубликован с другого аккаунта");
        return video;
    }

    void publish(Campaign c,Long uid,BrandInput a) {
        UUID job=a.id("jobId");
        Platform p=platform(a.required("platform",32));
        var t=task(c.getId(),uid,job,p);
        Instant now=Instant.now();
        check("INSPECTION".equals(t.get("status")) || (Set.of("RESERVED","PUBLISHED").contains(t.get("status"))
                && now.isBefore(time(t,"expires_at"))),
                "Срок публикации истёк или ролик уже подан");
        check(t.get("url")==null,"На этой площадке публикация уже подтверждена");
        String url=canonical(p,a.required("url",2048));
        String key=VideoUrls.videoKey(p,url);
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
        db.update("insert into brand_post(task_id,platform,url,video_key,published_at,views) values(?,?,?,?,?,?)",
                job,p.name(),url,key,Timestamp.from(posted),video.views());
        db.update("update brand_task set status='PUBLISHED' where id=?",job);
    }

    void pay(Campaign c,User u,BrandInput a) {
        UUID job=a.id("jobId");
        Platform p=platform(a.required("platform",32));
        var t=task(c.getId(),u.getId(),job,p);
        boolean review="REVIEW".equals(t.get("status"));
        check(("PUBLISHED".equals(t.get("status")) || review) && t.get("url")!=null,"Сначала подтвердите публикацию. Подать её можно один раз.");
        check(!review || p.name().equals(t.get("selected_platform")),"Для проверки уже выбрана другая площадка");
        String url=(String)t.get("url");
        Instant posted=time(t,"published_at"),at=review?time(t,"captured_at"):Instant.now();
        check(!at.isBefore(posted.plus(Duration.ofHours((int)t.get("delay")))) && at.isBefore(posted.plus(Duration.ofDays(7))),
                "Сейчас фиксация недоступна. Проверьте сроки подачи.");
        String recording=a.data().get("recordingKey")==null?"":a.field("recordingKey","",512);
        if (!recording.isEmpty()) media.verifyRecording(recording);
        ScrapeVideo snapshot=review?null:scrape(p,url,t);
        long views;
        if (snapshot==null || snapshot.views()==null) {
            if (!review) {
                db.update("update brand_task set status='REVIEW',captured_at=?,selected_platform=? where id=?",
                        Timestamp.from(at),p.name(),job);
                return;
            }
            check(!recording.isEmpty(),"Приложите запись экрана со статистикой на момент подачи");
            views=a.number("claimedViews",0,100000000000L);
        } else views=snapshot.views();
        var application=billing.submit(c,u,job,url,p,posted,views,at,snapshot);
        if (!recording.isEmpty()) application.setStatsRecordingKey(recording);
        em.flush();
        db.update("""
                update brand_task set status='SUBMITTED',application_id=?,selected_platform=?,views=?,captured_at=? where id=?
                """,application.getId(),p.name(),views,Timestamp.from(at),job);
        db.update("update brand_post set views=? where task_id=? and platform=?",views,job,p.name());
    }

    private static Instant time(Map<String,Object> row,String key) {
        return ((Timestamp)row.get(key)).toInstant();
    }
}
