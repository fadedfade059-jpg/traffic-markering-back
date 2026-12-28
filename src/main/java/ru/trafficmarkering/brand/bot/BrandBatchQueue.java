package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.service.delivery.DeliveryGuard;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

import static ru.trafficmarkering.brand.bot.BrandChat.INVALID;

/** Draft references are isolated from the worker until explicit consent. */
@Component
@RequiredArgsConstructor
final class BrandBatchQueue {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    @Autowired private DeliveryGuard guard = DeliveryGuard.standard();

    private SqlArrayValue allowedChats() {
        return new SqlArrayValue("bigint",guard.chats().toArray());
    }

    enum State { READY, PRESIGNED, UPLOADED, OK, DUPLICATE, FAILED, TOO_LARGE, NEEDS_CONSENT }
    record Item(BrandFiles.Media file, State state, String key, List<String> allowedPlatforms, String receipt) {
        Item(BrandFiles.Media file,State state,String key,List<String> allowedPlatforms) {
            this(file,state,key,allowedPlatforms,null);
        }
        Item registered(State result,Map<String,Object> video,UUID fallback) {
            String id=String.valueOf(video.get("id"));
            String profile=String.valueOf(video.getOrDefault("characterId",fallback));
            String label=id.substring(0,Math.min(8,id.length()))+" · "+profile.substring(0,Math.min(8,profile.length()));
            return new Item(file,result,key,allowedPlatforms,label);
        }
        Item {
            // V80 queued items without an explicit scope must never inherit new campaign rights.
            allowedPlatforms = allowedPlatforms==null ? List.of() : List.copyOf(allowedPlatforms);
        }
        Item with(State next) { return with(next,key); }
        Item with(State next,String objectKey) { return new Item(file,next,objectKey,allowedPlatforms); }
        boolean pending() { return state==State.READY || state==State.PRESIGNED || state==State.UPLOADED; }
    }
    record Batch(UUID id,long user,long chat,UUID campaign,UUID character,String destination,List<Item> items,
                 UUID lease,int revision,boolean finished) {
        boolean retryable() { return finished && items.stream().anyMatch(i -> i.state==State.FAILED); }
    }

    private String serialize(List<?> items) {
        try {
            return json.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Не удалось сохранить партию.");
        }
    }

    private Batch row(ResultSet r,int index) throws SQLException {
        try {
            var files = new ArrayList<>(Arrays.asList(json.readValue(r.getString("files"),Item[].class)));
            return new Batch(r.getObject("id",UUID.class),r.getLong("user_id"),r.getLong("chat_id"),
                    r.getObject("campaign_id",UUID.class),r.getObject("character_id",UUID.class),
                    r.getString("destination"),files,r.getObject("lease_id",UUID.class),
                    r.getInt("revision"),r.getTimestamp("finished_at")!=null);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Не удалось восстановить партию.");
        }
    }

    boolean authorized(long user,long chat,UUID campaign,UUID character) {
        if (!guard.allowsChat(chat)) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from studio_profile sp join users u on u.id=sp.user_id
                 join campaign c on c.customer_id=u.id join brand_character ch on ch.campaign_id=c.id
                 where u.id=? and sp.telegram_id=? and u.role in ('CUSTOMER','ADMIN','SUPER_ADMIN')
                   and c.id=? and c.brand_accounts and ch.id=?)
                """,Boolean.class,user,chat,campaign,character));
    }

    record Draft(UUID id,UUID campaign,UUID character,int batchId,List<BrandFiles.Media> files,
                 java.time.Instant expiresAt) {}

    private static final String OWNED = """
            exists(select from studio_profile sp join users u on u.id=sp.user_id
             join campaign c on c.customer_id=u.id join brand_character ch on ch.campaign_id=c.id
             where u.id=d.user_id and sp.telegram_id=d.chat_id and u.role in ('CUSTOMER','ADMIN','SUPER_ADMIN')
               and c.id=d.campaign_id and c.brand_accounts and ch.id=d.character_id)
            """;
    private static final String ACTIVE = " d.user_id=? and d.chat_id=? and d.expires_at>now() and " + OWNED;
    private static final String MATCH = ACTIVE + """
            and d.id=? and d.campaign_id=? and d.character_id=? and d.batch_id=? and jsonb_array_length(d.files)=?
            """;

    private Draft draft(ResultSet r,int index) throws SQLException {
        try {
            return new Draft(r.getObject("id",UUID.class),r.getObject("campaign_id",UUID.class),
                    r.getObject("character_id",UUID.class),r.getInt("batch_id"),
                    List.of(json.readValue(r.getString("files"),BrandFiles.Media[].class)),
                    r.getTimestamp("expires_at").toInstant());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Не удалось восстановить черновик.");
        }
    }

    List<Draft> drafts(long user,long chat,int page) {
        return db.query("select d.* from brand_bot_draft d where " + ACTIVE
                + " order by expires_at desc,id limit 7 offset ?",this::draft,user,chat,(long)Math.max(page,0)*BrandChat.PAGE);
    }

    Draft restore(long user,long chat,UUID id) {
        return db.query("select d.* from brand_bot_draft d where " + ACTIVE + " and d.id=?",
                this::draft,user,chat,id).stream().findFirst().orElseThrow(() -> new IllegalArgumentException(INVALID));
    }

    // Only append or rotate the confirmation. The first file fixes the expiry for the entire draft.
    Draft stage(long user,long chat,UUID id,UUID campaign,UUID character,int token,Draft before,List<BrandFiles.Media> files) {
        guard.requireChat(chat);
        var result = before==null ? db.query("""
                insert into brand_bot_draft(id,user_id,chat_id,campaign_id,character_id,batch_id,files)
                select ?,d.user_id,d.chat_id,d.campaign_id,d.character_id,?,?::jsonb
                from (values(?::bigint,?::bigint,?::uuid,?::uuid)) d(user_id,chat_id,campaign_id,character_id)
                where
                """ + OWNED + " on conflict(id) do nothing returning *",
                this::draft,id,token,serialize(files),user,chat,campaign,character)
                : db.query("update brand_bot_draft d set batch_id=?,files=?::jsonb where " + MATCH + " returning d.*",
                this::draft,token,serialize(files),user,chat,id,campaign,character,before.batchId,before.files.size());
        return result.stream().findFirst().orElseThrow(() -> new IllegalArgumentException(INVALID));
    }

    void cancel(long user,long chat,Draft d) {
        guard.requireChat(chat);
        if (db.update("delete from brand_bot_draft d where " + MATCH,
                user,chat,d.id,d.campaign,d.character,d.batchId,d.files.size())!=1) throw new IllegalArgumentException(INVALID);
    }

    boolean submit(long user,long chat,Draft d,String destination,List<String> scope) {
        if (!guard.allowsChat(chat)) return false;
        if (scope==null || scope.isEmpty() || !BrandChat.PLATFORMS.containsAll(scope) || new HashSet<>(scope).size()!=scope.size())
            throw new IllegalArgumentException(INVALID);
        var items = d.files.stream().map(m -> new Item(m,State.READY,null,scope)).toList();
        // One SQL statement: an expired, superseded or cancelled draft cannot enter the worker queue.
        return db.update("with accepted as (delete from brand_bot_draft d where " + MATCH + """
                and d.files=?::jsonb returning d.*)
                insert into brand_bot_batch(id,user_id,chat_id,campaign_id,character_id,destination,files)
                select id,user_id,chat_id,campaign_id,character_id,?,?::jsonb from accepted
                """,user,chat,d.id,d.campaign,d.character,d.batchId,d.files.size(),serialize(d.files),
                destination,serialize(items))==1;
    }

    void purgeExpired() {
        db.update("delete from brand_bot_draft where expires_at<=now() and (? or chat_id=any(?))",
                !guard.restricted(),allowedChats());
        db.update("""
                delete from brand_bot_batch where created_at<=now()-interval '24 hours'
                  and (lease_until is null or lease_until<now()) and (? or chat_id=any(?))
                """,!guard.restricted(),allowedChats());
    }

    List<UUID> ready() {
        return db.queryForList("""
                select id from brand_bot_batch where finished_at is null and (lease_until is null or lease_until<now())
                  and (? or chat_id=any(?))
                order by created_at limit 4
                """,UUID.class,!guard.restricted(),allowedChats());
    }

    Optional<Batch> claim(UUID id) {
        // The lease covers one transfer, not all 50 files. Never hold a database lock during I/O.
        return db.query("""
                update brand_bot_batch set lease_id=?,lease_until=now()+interval '20 minutes'
                where id=? and finished_at is null and (lease_until is null or lease_until<now())
                 and created_at>now()-interval '24 hours' and (? or chat_id=any(?))
                returning *
                """,this::row,UUID.randomUUID(),id,!guard.restricted(),allowedChats()).stream().findFirst();
    }

    boolean save(Batch b,boolean finish) {
        if (!guard.allowsChat(b.chat)) return false;
        return db.update("""
                update brand_bot_batch set files=?::jsonb,
                 lease_until=case when ? then null else now()+interval '20 minutes' end,
                 finished_at=case when ? then now() else null end
                where id=? and lease_id=? and finished_at is null and lease_until>now() and chat_id=?
                """,serialize(b.items),finish,finish,b.id,b.lease,b.chat)==1;
    }

    List<Batch> history(long user,long chat,int page) {
        return db.query("""
                select * from brand_bot_batch where user_id=? and chat_id=? and created_at>now()-interval '24 hours'
                 order by created_at desc,id limit 7 offset ?
                """,this::row,user,chat,(long)Math.max(page,0)*BrandChat.PAGE);
    }

    Batch find(long user,long chat,UUID id) {
        return db.query("""
                select * from brand_bot_batch where user_id=? and chat_id=? and id=?
                 and created_at>now()-interval '24 hours'
                """,this::row,user,chat,id).stream().findFirst().orElseThrow(() -> new IllegalArgumentException(INVALID));
    }

    boolean retry(Batch b,int revision) {
        if (!b.retryable() || b.revision!=revision || !authorized(b.user,b.chat,b.campaign,b.character)) return false;
        var next = b.items.stream().map(i -> i.state!=State.FAILED ? i
                : i.with(i.key==null ? State.READY : State.UPLOADED)).toList();
        return db.update("""
                update brand_bot_batch set revision=revision+1,finished_at=null,lease_id=null,lease_until=null,files=?::jsonb
                where id=? and user_id=? and chat_id=? and revision=? and finished_at is not null
                 and created_at>now()-interval '24 hours'
                """,serialize(next),b.id,b.user,b.chat,revision)==1;
    }
}
