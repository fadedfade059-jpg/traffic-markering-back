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
    private final BrandLegacyProof legacy;
    private final BrandAssignments assignments;
    private final BrandPublications publications;

    private User actor(Long id) {
        return users.findById(id).orElseThrow(()->new IllegalArgumentException("Войдите в Offer"));
    }

    @Transactional(readOnly=true)
    public List<Map<String,Object>> campaigns(Long userId) {
        Role role=actor(userId).getRole();
        boolean creator=role.implies(Role.CREATOR);
        if (!creator && !role.implies(Role.CUSTOMER)) return List.of();
        return queries.rows("""
                select c.id,coalesce(c.title,'Черновик') as title,c.customer_id=? as owner
                from campaign c where c.brand_accounts and
                  ((c.customer_id=? and ?) or (? and c.customer_id<>? and c.status='ACTIVE' and (c.starts_at is null or c.starts_at<=now())
                    and (c.ends_at is null or c.ends_at>=now()))
                  or (? and exists(select from brand_task t where t.campaign_id=c.id and t.creator_id=?)))
                order by c.created_at desc
                """,userId,userId,role.implies(Role.CUSTOMER),creator,userId,creator,userId);
    }

    private Campaign access(User u,UUID id,boolean lock) {
        Campaign c=(lock?campaigns.getByIdForUpdate(id):campaigns.getById(id))
                .filter(Campaign::isBrandAccounts).orElseThrow(()->new IllegalArgumentException("Бренд-оффер недоступен"));
        if (c.getCustomer().getId().equals(u.getId())) {
            check(u.getRole().implies(Role.CUSTOMER),"Требуется роль рекламодателя");
        } else {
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

    @Transactional(noRollbackFor=BrandPublications.ChangedQuote.class)
    public Map<String,Object> action(Long uid,UUID id,String op,Map<String,Object> args) {
        var a=new BrandInput(args);
        User u=actor(uid);
        Campaign c=access(u,id,!Set.of("options","upload","stats","publish","library","quote").contains(op));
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
                case "video" -> { return video(c,a); }
                case "seal" -> media.seal(id,a.id("videoId"));
                case "retryPreview" -> check(db.update("""
                        update brand_video set preview_attempts=0,preview_due=now(),preview_retried=true
                        where id=? and campaign_id=? and enabled and preview_key is null
                        and preview_attempts>=3 and preview_due<=now() and not preview_retried
                        """,a.id("videoId"),id)==1,"Повтор превью недоступен");
                case "toggle" -> check(db.update("update brand_video set enabled=? where id=? and campaign_id=?",
                        a.flag("enabled",true),a.id("videoId"),id)==1,"Ролик не найден");
                case "stats" -> { return map("stats",queries.stats(id,(int)a.number("days",0,365))); }
                default -> throw new IllegalArgumentException("Выберите действие рекламодателя");
            }
        } else {
            switch(op) {
                case "publish" -> publications.publish(c,uid,a);
                case "quote" -> { return publications.quote(c,u,a); }
                case "legacyRecording" -> { return legacy.upload(id,uid,a); }
                case "replaceRecording" -> legacy.replace(id,uid,a);
                case "recording" -> { return publications.recording(c,u,a); }
                case "pay" -> publications.pay(c,u,a);
                case "reconfirm" -> publications.reconfirm(c,u,a);
                case "archive" -> assignments.archive(id,uid,a.id("profileId"));
                case "reconnect" -> assignments.reconnect(id,uid,a);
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
        UUID request=create && a.data().containsKey("requestId") ? a.id("requestId") : null;
        if (request!=null && Boolean.TRUE.equals(db.queryForObject(
                "select exists(select from brand_character where campaign_id=? and request_id=?)",
                Boolean.class,campaign,request))) return;
        UUID id=create?UUID.randomUUID():a.id("id");
        var old=db.queryForList("select * from brand_character where campaign_id=? and id=?",campaign,id);
        check(create || !old.isEmpty(),"Профиль бренда не найден");
        Map<String,Object> row=create?Map.of():old.get(0);
        String name=a.field("name",(String)row.getOrDefault("name",""),100);
        check(!name.isBlank(),"Укажите название профиля бренда");
        String keys=(String)row.getOrDefault("avatars","");
        if (a.data().containsKey("avatarKeys")) {
            var files=a.list("avatarKeys",12);
            var accepted=new ArrayList<String>();
            for (String file:files) {
                if (file.startsWith("brand/"+campaign+"/avatars/") && Arrays.asList(keys.split(",")).contains(file))
                    accepted.add(file);
                else accepted.add(media.freeze(file,media.verify(campaign,file,false),"brand/"+campaign+"/avatars"));
            }
            keys=String.join(",",accepted);
        }
        Long rate=(Long)row.get("rate");
        if (a.data().containsKey("rate")) rate=a.data().get("rate")==null?null:a.number("rate",1,100000000);
        db.update("""
                insert into brand_character(id,campaign_id,name,bio,instructions,examples,avatars,rate,enabled,request_id) values(?,?,?,?,?,?,?,?,?,?)
                on conflict(id) do update set name=excluded.name,bio=excluded.bio,instructions=excluded.instructions,
                 examples=excluded.examples,avatars=excluded.avatars,rate=excluded.rate,enabled=excluded.enabled
                where brand_character.campaign_id=excluded.campaign_id
                """,id,campaign,name,a.field("bio",(String)row.getOrDefault("bio",""),3000),
                a.field("instructions",(String)row.getOrDefault("instructions",""),6000),
                a.field("examples",(String)row.getOrDefault("examples",""),6000),keys,rate,
                a.flag("enabled",(boolean)row.getOrDefault("enabled",true)),request);
    }

    public static final class DuplicateVideo extends IllegalArgumentException {
        private final Map<String,Object> receipt;
        public DuplicateVideo(Map<String,Object> row) {
            super("Этот ролик уже загружен");
            receipt=map("message",getMessage(),"code","DUPLICATE_VIDEO","id",row.get("id"),
                    "characterId",row.get("characterId"),"allowedPlatforms",row.get("allowedPlatforms"));
        }
        public Map<String,Object> receipt(){ return receipt; }
    }

    private Map<String,Object> video(Campaign c,BrandInput a) {
        UUID campaign=c.getId();
        UUID ch=a.id("characterId"), id=UUID.randomUUID();
        String key=a.required("key",512), title=a.required("title",255);
        check(Boolean.TRUE.equals(db.queryForObject("select exists(select from brand_character where campaign_id=? and id=?)",
                Boolean.class,campaign,ch)),"Проверьте профиль бренда");
        var existing=queries.rows("""
                select id,title,character_id as "characterId",array_to_string(allowed_platforms,',') as scope from brand_video
                where campaign_id=? and (upload_key=? or file_key=?)
                """,campaign,key,key);
        if (!existing.isEmpty()) {
            String scope=(String)existing.getFirst().remove("scope");
            existing.getFirst().put("allowedPlatforms",scope==null?null:List.of(scope.split(",")));
            if (!ch.toString().equals(existing.getFirst().get("characterId"))) throw new DuplicateVideo(existing.getFirst());
            return existing.getFirst();
        }
        var allowed=a.data().containsKey("allowedPlatforms") ? a.list("allowedPlatforms",3)
                : c.getPlatforms().stream().map(Enum::name).sorted().toList();
        check(!allowed.isEmpty(),"Сначала выберите площадки в оффере");
        for (String p:allowed) check(c.acceptsPlatform(platform(p)),"Площадка недоступна для этого оффера");
        String fingerprint=media.verify(campaign,key,true);
        var duplicate=queries.rows("""
                select id,character_id as "characterId",array_to_string(allowed_platforms,',') as scope
                from brand_video where campaign_id=? and fingerprint=?
                """,campaign,fingerprint);
        if (!duplicate.isEmpty()) {
            var saved=duplicate.getFirst();
            String scope=(String)saved.remove("scope");
            saved.put("allowedPlatforms",scope==null?null:List.of(scope.split(",")));
            throw new DuplicateVideo(saved);
        }
        String frozen=media.freeze(key,fingerprint,"brand/"+campaign+"/originals");
        check(db.update("""
                insert into brand_video(id,campaign_id,character_id,title,file_key,fingerprint,upload_key,allowed_platforms)
                values(?,?,?,?,?,?,?,string_to_array(?,',')) on conflict do nothing
                """,id,campaign,ch,title,frozen,fingerprint,key,String.join(",",allowed))==1,"Этот ролик уже загружен");
        return map("id",id.toString(),"title",title,"characterId",ch.toString(),"allowedPlatforms",allowed);
    }
}
