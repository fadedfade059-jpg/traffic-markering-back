package ru.trafficmarkering.service.promo;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.auth.CurrentUserService;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** Отчёт по дате активации. Баланс и текущие статусы читаются из одного снимка. */
@Service
@RequiredArgsConstructor
public class PromoAnalytics {
    private final CurrentUserService current;
    private final PromoAdmin admin;
    private final JdbcTemplate db;

    public record Review(long id, String role, @JsonFormat(shape=JsonFormat.Shape.STRING) Instant createdAt,
                         long userId, long matches, @JsonFormat(shape=JsonFormat.Shape.STRING) Instant expiresAt) {}
    public record Operation(String publicId, String role, String status,
                            @JsonFormat(shape=JsonFormat.Shape.STRING) Instant createdAt,
                            long amountKopecks, long discountKopecks, long commissionKopecks, long referralKopecks) {}
    public record Report(Metrics creators, Metrics customers, List<Review> reviews, List<Operation> operations) {}
    public static final class Metrics {
        public long activated, fromLink, attributed, invited, submitted, approved, eligible;
        public long requested, completed, repeatUsers, discountedUsers, usedKopecks, reservedKopecks;
        public long returnedKopecks, volumeKopecks, feeKopecks, referralKopecks, firstVolumeKopecks;
        public long waiting, active, exhausted, expired, remainingKopecks, expiredKopecks;
        public long declined, duplicates, ineligible;
    }

    private static final String COHORT="""
            WITH participants AS (
              SELECT a.*,f.available_at FROM promo_activation a LEFT JOIN promo_first_access f USING(user_id)
              WHERE code=? AND a.created_at>=?
            ), operations AS (
              SELECT a.user_id,a.role,t.public_id,t.id,t.status,t.created_at,tr.confirmed_at,abs(t.amount_kopecks) AS amount,
                     coalesce(d.discount_kopecks,0) AS discount, tr.commission_kopecks AS fee,
                     coalesce(rr.reward_kopecks,0) AS reward
              FROM participants a JOIN wallet w USING(user_id)
              JOIN wallet_transaction t ON t.wallet_id=w.id AND
                  t.type=CASE WHEN a.role='CUSTOMER' THEN 'TOP_UP' ELSE 'PAYOUT' END
              JOIN transfer tr ON tr.transaction_id=t.id
              LEFT JOIN promo_discount d ON d.transaction_id=t.id
              LEFT JOIN referral_reward rr ON rr.source_transaction_id=t.id
              WHERE t.created_at>=a.created_at OR d.transaction_id IS NOT NULL
            )
            """;

    private static final String PEOPLE=COHORT+"""
            , activity AS (
               SELECT creator_id, bool_or(ap.status IN ('APPROVED','COMPLETED')) AS approved
               FROM application ap JOIN participants p ON ap.creator_id=p.user_id AND p.role='CREATOR'
               WHERE ap.status<>'IN_PROGRESS' AND ap.video_url IS NOT NULL GROUP BY creator_id
            ), totals AS (
               SELECT user_id,count(*) AS attempts,
                  count(*) FILTER(WHERE status='CONFIRMED') AS completed,
                  count(*) FILTER(WHERE status IN ('PENDING','SENT')) AS pending,
                  sum(amount) FILTER(WHERE status='CONFIRMED') AS volume,
                  sum(discount) FILTER(WHERE status='CONFIRMED') AS used,
                  sum(discount) FILTER(WHERE status IN ('PENDING','SENT')) AS reserved,
                  sum(discount) FILTER(WHERE status IN ('EXPIRED','CANCELLED','REJECTED')) AS returned,
                  sum(fee) FILTER(WHERE status='CONFIRMED') AS fees,
                  sum(reward) FILTER(WHERE status='CONFIRMED') AS rewards,
                  (array_agg(amount ORDER BY coalesce(confirmed_at,created_at),id)
                       FILTER(WHERE status='CONFIRMED'))[1] AS first_volume
               FROM operations GROUP BY user_id
            )
            SELECT p.*,v.creator_id IS NOT NULL AS submitted,v.approved,totals.*,
                EXISTS(SELECT 1 FROM promo_review r WHERE r.user_id=p.user_id AND NOT r.approved) AS declined,
                EXISTS(SELECT 1 FROM promo_review r WHERE r.user_id=p.user_id AND r.approved IS NULL) AS review
            FROM participants p LEFT JOIN activity v ON p.user_id=v.creator_id
            LEFT JOIN totals ON totals.user_id=p.user_id
            """;

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Report report(String raw,int days) {
        current.require(Role.SUPER_ADMIN);
        if (days<0 || days>365) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Проверьте период.");
        PromoAdmin.Item item=admin.item(PromoService.normalize(raw));
        String key=item.code();
        Instant now=Instant.now();
        Timestamp since=Timestamp.from(days==0?Instant.EPOCH:now.minus(days,ChronoUnit.DAYS));
        Metrics creators=new Metrics(),customers=new Metrics();
        db.query(PEOPLE,rs->{
            boolean creator="CREATOR".equals(rs.getString("role"));
            Metrics m=creator?creators:customers;
            m.activated++;
            if(rs.getBoolean("from_link")) m.fromLink++;
            if(rs.getBoolean("attributed")) m.attributed++;
            if(rs.getBoolean("invited")) m.invited++;
            if(rs.getBoolean("submitted")) m.submitted++;
            if(rs.getBoolean("approved")) m.approved++;
            if(rs.getLong("attempts")>0) m.requested++;
            long done=rs.getLong("completed"),used=rs.getLong("used"),reserved=rs.getLong("reserved");
            if(done>0) m.completed++;
            if(done>1) m.repeatUsers++;
            if(used>0) m.discountedUsers++;
            m.usedKopecks+=used;
            m.reservedKopecks+=reserved;
            m.returnedKopecks+=rs.getLong("returned");
            m.volumeKopecks+=rs.getLong("volume");
            m.feeKopecks+=rs.getLong("fees");
            m.referralKopecks+=rs.getLong("rewards");
            m.firstVolumeKopecks+=rs.getLong("first_volume");
            Timestamp start=rs.getTimestamp("available_at");
            if(!creator||start!=null) m.eligible++;
            if(rs.getBoolean("declined")) m.declined++;
            else if(!creator){
                if(done>0) m.exhausted++;
                else if(rs.getLong("pending")==0) m.active++;
            } else if(start==null) m.waiting++;
            else if(used>=item.capKopecks()) m.exhausted++;
            else {
                long rest=Math.max(0,item.capKopecks()-used-reserved);
                if(!now.isBefore(start.toInstant().plus(item.days(),ChronoUnit.DAYS))) {
                    m.expired++;
                    m.expiredKopecks+=rest;
                } else if(!rs.getBoolean("review")&&rest>0) {
                    m.active++;
                    m.remainingKopecks+=rest;
                }
            }
        },key,since);
        db.query("""
                SELECT role,sum(duplicates) AS duplicates,sum(ineligible) AS ineligible
                FROM promo_attempt WHERE code=? AND day>=? GROUP BY role
                """,rs->{
            Metrics m="CREATOR".equals(rs.getString("role"))?creators:customers;
            m.duplicates=rs.getLong("duplicates");
            m.ineligible=rs.getLong("ineligible");
        },key,since.toInstant().atZone(ZoneId.of("Europe/Moscow")).toLocalDate());
        List<Operation> ops=db.query(COHORT+"""
                SELECT * FROM operations ORDER BY created_at DESC,id DESC LIMIT 50
                """,(rs,i)->new Operation(rs.getString("public_id"),rs.getString("role"),
                rs.getString("status"),rs.getTimestamp("created_at").toInstant(),rs.getLong("amount"),
                rs.getLong("discount"),rs.getLong("fee"),rs.getLong("reward")),key,since);
        List<Review> reviews=db.query("""
                SELECT r.id,a.role,r.created_at,a.user_id, f.available_at,
                    (SELECT count(DISTINCT d.user_id) FROM promo_discount d JOIN wallet_transaction t
                     ON d.transaction_id=t.id WHERE d.address_key=r.address_key AND d.user_id<>a.user_id
                     AND t.status IN ('PENDING','SENT','CONFIRMED')) AS matches
                FROM promo_review r JOIN promo_activation a USING(user_id) JOIN promo_first_access f USING(user_id)
                WHERE a.code=? AND r.approved IS NULL AND f.available_at>? ORDER BY r.created_at
                """,(rs,i)->new Review(rs.getLong(1),rs.getString(2),rs.getTimestamp(3).toInstant(),
                    rs.getLong(4),rs.getLong(6),rs.getTimestamp(5).toInstant().plus(item.days(),ChronoUnit.DAYS)),
                key,Timestamp.from(now.minus(item.days(),ChronoUnit.DAYS)));
        return new Report(creators,customers,reviews,ops);
    }
}
