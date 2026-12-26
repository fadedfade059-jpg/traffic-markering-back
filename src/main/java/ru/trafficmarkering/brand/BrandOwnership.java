package ru.trafficmarkering.brand;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.trafficmarkering.model.application.Platform;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static ru.trafficmarkering.brand.BrandInput.check;

/** An archived profile remains the identity of its existing placements. */
final class BrandOwnership {
    private static final String RECONNECT="Подтвердите исходный аккаунт на этой площадке и восстановите связь с заданием";
    private static final Set<String> OPEN=Set.of("PUBLISHED","RESERVED","INSPECTION","REVIEW","SUBMITTED");
    private BrandOwnership() {}

    private record Slot(UUID profile,UUID account,String external,String status,String selected) {}
    private record Account(UUID id,Long owner,String username,boolean eligible) {}
    private record Binding(Slot slot,List<Account> active) {
        boolean connected() { return active.stream().anyMatch(a->a.id.equals(slot.account)); }
    }

    /** Caller holds the campaign transaction. Keep profile and account locks through the decision. */
    private static Binding lock(JdbcTemplate db,UUID campaign,Long creator,UUID job,Platform platform) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Проверка привязки требует транзакции");
        if (platform==null || creator==null || campaign==null || job==null) return null;
        var slots=db.query("""
                select bp.id,bp.account_id,bp.external_id,t.status,t.selected_platform
                from brand_task t join brand_slot sl on sl.task_id=t.id and sl.video_id=t.video_id
                join brand_video v on v.id=t.video_id and v.campaign_id=t.campaign_id
                join brand_profile bp on bp.id=sl.profile_id and bp.character_id=v.character_id
                    and bp.creator_id=t.creator_id and bp.platform=sl.platform
                where t.campaign_id=? and t.creator_id=? and t.id=? and sl.platform=? and btrim(bp.external_id)<>''
                for update of t,sl,bp
                """,(rs,n)->new Slot(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),
                rs.getString(4),rs.getString(5)),campaign,creator,job,platform.name());
        if (slots.size()!=1) return null;
        Slot slot=slots.getFirst();
        // OAuth and profile verification may create separate rows for the same stable identity.
        // Lock even revoked matches to prevent reactivation or reassignment during a decision.
        var accounts=db.query("""
                select id,user_id,coalesce(nullif(username,''),nullif(display_name,''),external_id),
                       status='ACTIVE' and platform=? and external_id=?
                from social_account where id=? or (platform=? and external_id=?)
                order by id for share
                """,(rs,n)->new Account(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),rs.getBoolean(4)),
                platform.name(),slot.external,slot.account,platform.name(),slot.external);
        if (accounts.stream().anyMatch(a->!creator.equals(a.owner) && (a.eligible || a.id.equals(slot.account))))
            return null;
        return new Binding(slot,accounts.stream().filter(Account::eligible).toList());
    }

    static boolean connected(JdbcTemplate db,UUID campaign,Long creator,UUID job,Platform platform) {
        var binding=lock(db,campaign,creator,job,platform);
        return binding!=null && binding.connected();
    }

    static String require(JdbcTemplate db,UUID campaign,Long creator,UUID job,Platform platform) {
        var binding=lock(db,campaign,creator,job,platform);
        check(binding!=null && binding.connected(),RECONNECT);
        return binding.slot.external;
    }

    static void reconnect(JdbcTemplate db,UUID campaign,Long creator,UUID job,Platform platform,UUID requested) {
        var binding=lock(db,campaign,creator,job,platform);
        check(binding!=null && OPEN.contains(binding.slot.status) && platform.name().equals(binding.slot.selected),RECONNECT);
        Slot slot=binding.slot;
        if (binding.connected()) {
            check(requested==null || requested.equals(slot.account),RECONNECT);
            return;
        }
        var candidates=binding.active.stream().filter(a->requested==null || a.id.equals(requested)).toList();
        check(!candidates.isEmpty(),RECONNECT);
        check(candidates.size()==1,"Выберите одну из подтверждённых привязок исходного аккаунта");
        Account replacement=candidates.getFirst();
        check(db.update("""
                update brand_profile set account_id=?,username=?
                where id=? and account_id=? and creator_id=? and platform=? and external_id=?
                """,replacement.id,replacement.username,slot.profile,slot.account,creator,platform.name(),slot.external)==1,
                RECONNECT);
    }
}
