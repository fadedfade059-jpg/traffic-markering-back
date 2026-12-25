package ru.trafficmarkering.brand;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.UserRepository;
import java.time.Instant;
import java.util.*;
import static ru.trafficmarkering.brand.BrandInput.*;

@Service
@RequiredArgsConstructor
public class BrandService {
    private final JdbcTemplate db;
    private final GetterCampaign campaigns;
    private final UserRepository users;
    private final BrandQueries queries;
    private final BrandMedia media;
    private final BrandAssignments assignments;
    private final BrandPublications publications;

    private User actor(Long id) {
        return users.findById(id).orElseThrow(()->new IllegalArgumentException("Войдите в Offer"));
    }

    @Transactional(readOnly=true)
    public List<Map<String,Object>> campaigns(Long userId) {
        boolean creator=actor(userId).getRole().implies(Role.CREATOR);
        return queries.rows("""
                select c.id,coalesce(c.title,'Черновик') as title,c.customer_id=? as owner
                from campaign c where c.brand_accounts and
                  (c.customer_id=? or (? and c.status='ACTIVE' and (c.starts_at is null or c.starts_at<=now())
                    and (c.ends_at is null or c.ends_at>=now()))
                  or exists(select from brand_task t where t.campaign_id=c.id and t.creator_id=?))
                order by c.created_at desc
                """,userId,userId,creator,userId);
    }

    private Campaign access(User u,UUID id,boolean lock) {
        Campaign c=(lock?campaigns.getByIdForUpdate(id):campaigns.getById(id))
                .filter(Campaign::isBrandAccounts).orElseThrow(()->new IllegalArgumentException("Бренд-оффер недоступен"));
        if (!c.getCustomer().getId().equals(u.getId())) {
            check(u.getRole().implies(Role.CREATOR) && (c.acceptsApplicationsAt(Instant.now()) ||
                    Boolean.TRUE.equals(db.queryForObject("select exists(select from brand_task where campaign_id=? and creator_id=?)",
                            Boolean.class,id,u.getId()))),"Оффер недоступен");
        }
        return c;
    }

    @Transactional(readOnly=true)
    public Map<String,Object> view(Long uid,UUID id) {
        Campaign c=access(actor(uid),id,false);
        return queries.view(c,uid,c.getCustomer().getId().equals(uid));
    }

    @Transactional
    public Map<String,Object> action(Long uid,UUID id,String op,Map<String,Object> args) {
        var a=new BrandInput(args);
        User u=actor(uid);
        Campaign c=access(u,id,!Set.of("options","upload","stats","publish","library").contains(op));
        boolean owner=c.getCustomer().getId().equals(uid);
        if (owner) {
            switch(op) {
                case "settings" -> {
                    long cap=a.number("cap",1,1000000000),bonus=a.number("bonus",0,1000000000),goal=a.number("goal",0,100000);
                    check((goal>0)==(bonus>0),"Укажите и бонус, и количество роликов или обнулите оба поля");
                    db.update("""
                            insert into brand_config(campaign_id,cap,bonus,goal,delay) values(?,?,?,?,?)
                            on conflict(campaign_id) do update set cap=excluded.cap,bonus=excluded.bonus,goal=excluded.goal,delay=excluded.delay
                            """,id,cap,bonus,goal,a.number("delay",0,167));
                }
                case "character" -> character(id,a);
                case "upload" -> { return media.presign(id,a); }
                case "library" -> { return queries.library(id,a.id("characterId"),a.number("offset",0,10000000)); }
                case "video" -> { return video(id,a); }
                case "resolve" -> {
                    UUID job=a.id("jobId");
                    check(db.update("update brand_task set status='EXPIRED' where id=? and campaign_id=? and status='INSPECTION'",job,id)==1,
                            "Задание уже проверено");
                    db.update("delete from brand_slot where task_id=?",job);
                }
                case "toggle" -> check(db.update("update brand_video set enabled=? where id=? and campaign_id=?",
                        a.flag("enabled",true),a.id("videoId"),id)==1,"Ролик не найден");
                case "stats" -> { return map("stats",queries.stats(id,(int)a.number("days",0,365))); }
                default -> throw new IllegalArgumentException("Выберите действие рекламодателя");
            }
        } else {
            switch(op) {
                case "publish" -> publications.publish(c,uid,a);
                case "pay" -> publications.pay(c,u,a);
                case "archive" -> assignments.archive(id,uid,a.id("profileId"));
                case "bind","options","reserve" -> {
                    check(c.acceptsApplicationsAt(Instant.now()),"Новые выдачи приостановлены");
                    if ("bind".equals(op)) assignments.bind(c,uid,a);
                    else {
                        var result=assignments.choose(c,uid,a,"reserve".equals(op));
                        if (result!=null) return result;
                    }
                }
                default -> throw new IllegalArgumentException("Действие недоступно");
            }
        }
        return queries.view(c,uid,owner);
    }

    private void character(UUID campaign,BrandInput a) {
        boolean create=a.data().get("id")==null;
        UUID id=create?UUID.randomUUID():a.id("id");
        var old=db.queryForList("select * from brand_character where campaign_id=? and id=?",campaign,id);
        check(create || !old.isEmpty(),"Профиль бренда не найден");
        Map<String,Object> row=create?Map.of():old.get(0);
        String name=a.field("name",(String)row.getOrDefault("name",""),100);
        check(!name.isBlank(),"Укажите название профиля бренда");
        String keys=(String)row.getOrDefault("avatars","");
        if (a.data().containsKey("avatarKeys")) {
            var files=a.list("avatarKeys",12);
            for (String file:files) if (!Arrays.asList(keys.split(",")).contains(file)) media.verify(campaign,file,false);
            keys=String.join(",",files);
        }
        Long rate=(Long)row.get("rate");
        if (a.data().containsKey("rate")) rate=a.data().get("rate")==null?null:a.number("rate",1,100000000);
        db.update("""
                insert into brand_character(id,campaign_id,name,bio,instructions,examples,avatars,rate,enabled) values(?,?,?,?,?,?,?,?,?)
                on conflict(id) do update set name=excluded.name,bio=excluded.bio,instructions=excluded.instructions,
                 examples=excluded.examples,avatars=excluded.avatars,rate=excluded.rate,enabled=excluded.enabled
                where brand_character.campaign_id=excluded.campaign_id
                """,id,campaign,name,a.field("bio",(String)row.getOrDefault("bio",""),3000),
                a.field("instructions",(String)row.getOrDefault("instructions",""),6000),
                a.field("examples",(String)row.getOrDefault("examples",""),6000),keys,rate,
                a.flag("enabled",(boolean)row.getOrDefault("enabled",true)));
    }

    private Map<String,Object> video(UUID campaign,BrandInput a) {
        UUID ch=a.id("characterId"), id=UUID.randomUUID();
        String key=a.required("key",512), title=a.required("title",255);
        check(Boolean.TRUE.equals(db.queryForObject("select exists(select from brand_character where campaign_id=? and id=?)",
                Boolean.class,campaign,ch)),"Проверьте профиль бренда");
        String fingerprint=media.verify(campaign,key,true);
        check(db.update("""
                insert into brand_video(id,campaign_id,character_id,title,file_key,fingerprint)
                values(?,?,?,?,?,?) on conflict do nothing
                """,id,campaign,ch,title,key,fingerprint)==1,"Этот ролик уже загружен");
        return map("id",id.toString(),"title",title);
    }
}
