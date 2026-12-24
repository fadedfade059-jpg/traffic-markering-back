package ru.trafficmarkering.service.promo;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.wallet.WalletLedger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class PromoService {
    private final JdbcTemplate db;
    private final CurrentUserService current;
    private final WalletLedger ledger;
    private final PromoClock clock;

    public record Benefit(String code, Role role, String state, Integer days, Long limitKopecks,
                          Long remainingKopecks, long usedKopecks, long reservedKopecks,
                          @JsonFormat(shape=JsonFormat.Shape.STRING) Instant startsAt,
                          @JsonFormat(shape=JsonFormat.Shape.STRING) Instant expiresAt) {}

    /** Отказ до любой проводки. Фиксируем только факт попытки или необходимость проверки. */
    public static final class ReviewRequired extends ResponseStatusException {
        private ReviewRequired() {
            super(HttpStatus.CONFLICT, "Скидка на проверке. Обновите расчёт. Можно подать заявку с обычной комиссией.");
        }
    }

    private static final class Ineligible extends ResponseStatusException {
        Ineligible(String reason) { super(HttpStatus.CONFLICT, reason); }
    }

    static String normalize(String code) {
        String key = code == null ? "" : code.trim();
        if (!key.matches("[A-Za-z0-9_-]{3,18}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Проверьте промокод. Допустимы 3–18 латинских букв, цифры, дефис и подчёркивание.");
        return key.toUpperCase(Locale.ROOT);
    }

    private User customerOrCreator() {
        User user = current.require();
        if (!Role.selfRegistrable().contains(user.getRole()) || user.getVerifiedAt() == null)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Нужна подтверждённая учётная запись участника.");
        return user;
    }

    @Transactional(readOnly = true)
    public Benefit mine() {
        User user = customerOrCreator();
        return benefit(user.getId(), user.getRole());
    }

    @Transactional(noRollbackFor = Ineligible.class)
    public Benefit apply(String raw, boolean fromLink) {
        User user = customerOrCreator();
        String key = normalize(raw);
        long id = user.getId();
        Role role = user.getRole();
        Wallet wallet = ledger.lockWallet(user);
        record Policy(boolean enabled, boolean accepts, boolean newUser) {}
        Policy p = db.query("""
                SELECT NOT paused, CASE WHEN ? THEN creators ELSE customers END, created_at <= ?
                FROM promo_code c WHERE code=? FOR UPDATE
                """, (rs, i) -> new Policy(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3)),
                role == Role.CREATOR, Timestamp.from(user.getCreatedAt()), key).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Промокод не найден."));
        if (exists("SELECT 1 FROM promo_activation WHERE user_id=?", id))
            throw deny(key,role,true,"Вы уже использовали промокод.");
        if (!p.enabled()) throw conflict("Активация приостановлена.");
        // Новый снимок после ожидания блокировки кода. Последнее место нельзя выдать дважды.
        if (exists("""
                SELECT 1 FROM promo_code c WHERE code=? AND max_users IS NOT NULL AND
                (SELECT count(*) FROM promo_activation a WHERE a.code=c.code)>=max_users
                """, key)) throw conflict("Все места по этому промокоду заняты.");
        if (!p.accepts()) throw deny(key,role,false,"Промокод предназначен для другой роли.");
        if (role == Role.CREATOR) {
            if (!p.newUser()) throw deny(key,role,false,"Акция доступна креаторам, зарегистрированным после её начала.");
            if (exists("SELECT 1 FROM promo_first_access WHERE user_id=?", id)
                    || exists("SELECT 1 FROM wallet_transaction WHERE wallet_id=? AND type='PAYOUT'",wallet.getId())
                    || (clock.eligible(wallet.balance()) &&
                    !exists("SELECT 1 FROM creator_profile WHERE user_id=? AND trust_level='BLOCKED'",id)))
                throw deny(key,role,false,"Промокод можно применить только до первого доступа к выводу.");
        } else if (exists("""
                SELECT 1 FROM wallet_transaction WHERE wallet_id=? AND type='TOP_UP'
                AND status IN ('PENDING','SENT','CONFIRMED','DONE')
                """,wallet.getId())) {
            throw deny(key,role,false,"Примените код до первого пополнения. Проверьте незавершённые заявки.");
        }
        // Привязанная учётная запись Telegram — дополнительный признак. Не сохраняем её номер.
        String login = db.query("""
                SELECT telegram_id FROM studio_profile WHERE user_id=? AND telegram_id>0 AND telegram_linked_at IS NOT NULL
                """,(rs,i)->digest("promo-login:"+rs.getLong(1)),id).stream().findFirst().orElse(null);
        int inserted = db.update("""
                INSERT INTO promo_activation(user_id,code,role,from_link,attributed,invited,login_key)
                SELECT u.id,c.code,u.role,?,EXISTS (SELECT 1 FROM traffic_registration tr
                    JOIN traffic_visit v USING(event_id) WHERE tr.user_id=u.id AND v.code=c.source_code),
                    u.referred_by IS NOT NULL,?
                FROM users u CROSS JOIN promo_code c WHERE c.code=? AND u.id=? AND u.role=?
                ON CONFLICT DO NOTHING
                """,fromLink,login,key,id,role.name());
        if (inserted==0) throw deny(key,role,true,"Повторная активация недоступна.");
        return benefit(id,role);
    }

    private Ineligible deny(String code, Role role, boolean duplicate, String reason) {
        db.update("""
                INSERT INTO promo_attempt(code,role,day,duplicates,ineligible)
                VALUES (?,?,(clock_timestamp() AT TIME ZONE 'Europe/Moscow')::date,?,?)
                ON CONFLICT (code,role,day) DO UPDATE SET
                    duplicates=promo_attempt.duplicates+excluded.duplicates,
                    ineligible=promo_attempt.ineligible+excluded.ineligible
                """,code,role.name(),duplicate?1:0,duplicate?0:1);
        return new Ineligible(reason);
    }

    private Benefit benefit(long user, Role role) {
        return db.query("""
                SELECT a.code,c.days,c.cap_kopecks,c.customer_cap_kopecks,f.available_at,
                    coalesce(sum(d.discount_kopecks) FILTER (WHERE t.status='CONFIRMED'),0) AS used,
                    coalesce(sum(d.discount_kopecks) FILTER (WHERE t.status IN ('PENDING','SENT')),0) AS reserved,
                    count(*) FILTER (WHERE t.status='CONFIRMED')>0 AS completed,
                    count(*) FILTER (WHERE t.status IN ('PENDING','SENT'))>0 AS pending,
                    EXISTS (SELECT 1 FROM promo_review r WHERE r.user_id=a.user_id AND approved IS NULL) AS review,
                    EXISTS (SELECT 1 FROM promo_review r WHERE r.user_id=a.user_id AND NOT approved) AS declined
                FROM promo_activation a JOIN promo_code c ON c.code=a.code
                LEFT JOIN promo_first_access f USING(user_id)
                LEFT JOIN promo_discount d USING(user_id)
                LEFT JOIN wallet_transaction t ON t.id=d.transaction_id
                WHERE a.user_id=? AND a.role=?
                GROUP BY a.user_id,c.code,f.available_at
                """,(rs,i)->{
            boolean creator=role==Role.CREATOR;
            Integer days=creator?rs.getInt("days"):null;
            Long limit=rs.getObject(creator?"cap_kopecks":"customer_cap_kopecks", Long.class);
            long used=rs.getLong("used"), reserved=rs.getLong("reserved");
            Long left=limit==null?null:Math.max(0,limit-used-reserved);
            Timestamp first=rs.getTimestamp("available_at");
            Instant start=creator&&first!=null?first.toInstant():null;
            Instant end=start==null?null:start.plus(days,ChronoUnit.DAYS);
            String state;
            if (!creator) state=rs.getBoolean("completed")?"USED":rs.getBoolean("pending")?"RESERVED":"ACTIVE";
            else if (start==null) state="WAITING";
            else if (rs.getBoolean("declined")) state="DECLINED";
            else if (used>=limit) state="USED";
            else if (!Instant.now().isBefore(end)) state="EXPIRED";
            else if (rs.getBoolean("review")) state="REVIEW";
            else if (left==0) state=reserved>0?"RESERVED":"USED";
            else state="ACTIVE";
            return new Benefit(rs.getString("code"),role,state,days,limit,
                    state.equals("ACTIVE")?left:Long.valueOf(0),used,reserved,start,end);
        },user,role.name()).stream().findFirst().orElse(new Benefit(null,role,"NONE",null,null,null,0,0,null,null));
    }

    /** Под блокировкой кошелька, до резервирования средств. */
    @Transactional(propagation=Propagation.MANDATORY, noRollbackFor=ReviewRequired.class)
    public long payoutDiscount(long user, long standard, PayoutNetwork network, String address) {
        Benefit b=benefit(user,Role.CREATOR);
        if (!"ACTIVE".equals(b.state()) || standard<=0) return 0L;
        String key=addressKey(network,address);
        // Параллельные заявки разных пользователей с одними реквизитами проверяем последовательно.
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 80))",(rs,i)->true,key);
        if (exists("""
                SELECT 1 FROM promo_discount d JOIN wallet_transaction t ON t.id=d.transaction_id
                WHERE address_key=? AND user_id<>? AND t.status IN ('PENDING','SENT','CONFIRMED')
                """,key,user) && !exists("""
                SELECT 1 FROM promo_review WHERE user_id=? AND address_key=? AND approved
                """,user,key)) {
            db.update("INSERT INTO promo_review(user_id,address_key) VALUES (?,?) ON CONFLICT DO NOTHING",user,key);
            throw new ReviewRequired();
        }
        return Instant.now().isBefore(b.expiresAt()) ? Math.min(standard,b.remainingKopecks()) : 0L;
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public void recordPayout(long user,long tx,long standard,long discount,PayoutNetwork network,String address) {
        if (discount>0) record(user,tx,standard,discount,addressKey(network,address));
    }

    private void record(long user,long tx,long standard,long discount,String key) {
        db.update("""
                INSERT INTO promo_discount(transaction_id,user_id,standard_kopecks,discount_kopecks,address_key)
                VALUES (?,?,?,?,?)
                """,tx,user,standard,discount,key);
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public long reserveTopUp(long userId, long transactionId, long standardCommissionKopecks) {
        Benefit b=benefit(userId,Role.CUSTOMER);
        if ("RESERVED".equals(b.state())) throw conflict("Скидка уже в открытой заявке на первое пополнение.");
        if (!"ACTIVE".equals(b.state())) return 0;
        if (otherTopUp(userId,transactionId)) throw conflict("Сначала завершите предыдущую заявку на пополнение.");
        long discount=b.limitKopecks()==null ? standardCommissionKopecks :
                Math.min(standardCommissionKopecks,b.limitKopecks());
        // Даже при округлении комиссии в ноль право расходуется на первом пополнении.
        record(userId,transactionId,standardCommissionKopecks,discount,null);
        return discount;
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public void confirmTopUp(long userId, long transactionId) {
        if (exists("SELECT 1 FROM promo_discount WHERE transaction_id=? AND user_id=?",transactionId,userId)) {
            // Финансист вправе подтвердить фактически пришедший поздний платёж, если
            // скидка ещё не занята другой заявкой и пополнение по-прежнему первое.
            if (otherTopUp(userId,transactionId))
                throw conflict("Есть другое пополнение. Сверьте платёж и резерв скидки перед зачислением.");
        } else if (exists("SELECT 1 FROM wallet_transaction WHERE id=? AND status='EXPIRED'",transactionId)
                && exists("SELECT 1 FROM promo_activation WHERE user_id=? AND role='CUSTOMER'",userId)) {
            Benefit b=benefit(userId,Role.CUSTOMER);
            if ("RESERVED".equals(b.state()))
                throw conflict("Открыта другая заявка со скидкой. Сначала сверьте её с поступившим платежом.");
            if ("ACTIVE".equals(b.state())) {
                // Старая цена не меняется. Фиксируем первый успех с нулевой скидкой.
                long original=db.queryForObject("SELECT commission_kopecks FROM transfer WHERE transaction_id=?",
                        Long.class,transactionId);
                record(userId,transactionId,original,0,null);
            }
        }
    }

    private boolean otherTopUp(long user,long tx) {
        return exists("""
                SELECT 1 FROM wallet_transaction t JOIN wallet w ON t.wallet_id=w.id
                WHERE w.user_id=? AND t.id<>? AND t.type='TOP_UP' AND t.status IN ('PENDING','SENT','CONFIRMED','DONE')
                """,user,tx);
    }
    private boolean exists(String sql,Object... args) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS("+sql+")",Boolean.class,args));
    }
    static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT,reason);
    }
    private static String addressKey(PayoutNetwork network,String address) {
        String canonical=switch(network){
            case BEP20 -> address.toLowerCase(Locale.ROOT);
            case TON -> HexFormat.of().formatHex(java.util.Base64.getUrlDecoder()
                    .decode(address.replace('+','-').replace('/','_')),1,34);
            default -> address;
        };
        return digest(network.name()+":"+canonical);
    }
    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
