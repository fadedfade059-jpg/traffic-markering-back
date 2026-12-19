package ru.trafficmarkering.service.moderation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.dto.wallet.OperationDetailDTO;
import ru.trafficmarkering.dto.wallet.OperationRowDTO;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Только development. Проекция на обычную карточку выполняется в памяти без записи в кошелёк. */
@Service
public class PayoutTrials {
    private static final long AMOUNT = 10_000L;
    private static final String PREFIX = "TEST-";
    private final JdbcTemplate db;
    private final CommissionProperties fees;
    private final boolean enabled;

    public PayoutTrials(JdbcTemplate db, CommissionProperties fees,
                        @Value("${RAILWAY_ENVIRONMENT_NAME:}") String environment) {
        this.db = db;
        this.fees = fees;
        this.enabled = "development".equals(environment);
    }

    public boolean enabled() { return enabled; }

    public static boolean matches(String code) {
        return code != null && code.startsWith(PREFIX);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Тестовая выплата недоступна");
    }

    private void check(User user) {
        if (!enabled || !user.getRole().canManagePayouts()) throw missing();
    }

    @Transactional
    public OperationDetailDTO create(User user, PayoutNetwork network) {
        check(user);
        String code = PREFIX + UUID.randomUUID().toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        long commission = fees.commissionOf(AMOUNT);
        if (commission + network.networkFeeKopecks() >= AMOUNT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Тестовая сумма не покрывает обе комиссии");
        }
        if (db.update("""
                insert into payout_trial(public_id, tester_id, network, amount, commission, fee)
                values (?,?,?,?,?,?) on conflict do nothing
                """, code, user.getId(), network.name(), AMOUNT, commission, network.networkFeeKopecks()) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Сначала завершите предыдущую тестовую выплату");
        }
        return detail(user, code);
    }

    private List<Transfer> rows(User user, String condition, Object... args) {
        check(user);
        return db.query("select * from payout_trial where tester_id = ? " + condition, ps -> {
            ps.setLong(1, user.getId());
            for (int i = 0; i < args.length; i++) ps.setObject(i + 2, args[i]);
        }, (rs, i) -> {
            String code = rs.getString("public_id");
            WalletTransactionStatus status = WalletTransactionStatus.valueOf(rs.getString("status"));
            var transaction = WalletTransaction.builder().publicId(code).type(WalletTransactionType.PAYOUT)
                    .wallet(Wallet.builder().user(User.builder().name("Тестовый креатор").build()).build())
                    .status(status).amountKopecks(-rs.getLong("amount")).balanceAfterKopecks(0L)
                    .createdAt(rs.getTimestamp("created_at").toInstant()).comment("Тест без движения денег").build();
            Instant claimed = instant(rs.getTimestamp("claimed_at"));
            Instant sent = instant(rs.getTimestamp("sent_at"));
            Instant closed = instant(rs.getTimestamp("closed_at"));
            return Transfer.builder().trial(true).transaction(transaction).usdtRate(BigDecimal.ONE)
                    .network(PayoutNetwork.valueOf(rs.getString("network"))).commissionKopecks(rs.getLong("commission"))
                    .networkFeeKopecks(rs.getLong("fee")).payoutApprovedAt(rs.getTimestamp("approved_at").toInstant())
                    .claimedAt(claimed).claimedBy(claimed == null ? null : user).sentAt(sent).closedAt(closed)
                    .processedBy(sent != null || closed != null ? user : null).txId(sent == null ? null : "DEMO-" + code)
                    .confirmedAt(status == WalletTransactionStatus.CONFIRMED ? closed : null)
                    .rejectReason(rs.getString("reason")).build();
        });
    }

    private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }

    private Transfer one(User user, String code) {
        if (!matches(code)) throw missing();
        return rows(user, "and public_id = ?", code).stream().findFirst().orElseThrow(PayoutTrials::missing);
    }

    public OperationDetailDTO detail(User user, String code) {
        Transfer t = one(user, code);
        return OperationDetailDTO.from(t.getTransaction(), t, ignored -> null);
    }

    public List<OperationRowDTO> includeOwn(User user, List<OperationRowDTO> real) {
        if (!enabled) return real;
        List<OperationRowDTO> all = new ArrayList<>();
        for (Transfer t : rows(user, "order by (status in ('PENDING','SENT')) desc, created_at desc limit 25")) {
            all.add(OperationRowDTO.from(t.getTransaction(), t));
        }
        all.addAll(real);
        return all;
    }

    PayoutDesk.Card active(User user) {
        if (!enabled) return null;
        return rows(user, "and status in ('PENDING','SENT')").stream().findFirst().map(this::card).orElse(null);
    }

    PayoutDesk.Card card(User user, String code) {
        return card(one(user, code));
    }

    private PayoutDesk.Card card(Transfer t) {
        var w = t.getTransaction();
        User owner = t.getClaimedBy();
        return new PayoutDesk.Card(0, w.getPublicId(), w.getCreatedAt(), w.getStatus(), "Тест без перевода денег",
                t.getNetwork(), null, -w.amount(), t.commission(), t.getNetworkFeeKopecks(),
                owner == null ? null : owner.getId(), owner == null ? null : owner.getName(), t.getClaimedAt(),
                t.getTxId(), t.getPayoutApprovedAt());
    }

    private OperationDetailDTO changed(User user, String code, int affected) {
        if (affected != 1) {
            one(user, code);
            throw PayoutDesk.stale();
        }
        return detail(user, code);
    }

    @Transactional
    public OperationDetailDTO claim(User user, String code) {
        check(user);
        return changed(user, code, db.update("""
                update payout_trial set claimed_at = clock_timestamp()
                where tester_id = ? and public_id = ? and status = 'PENDING' and claimed_at is null
                """, user.getId(), code));
    }

    @Transactional
    public OperationDetailDTO release(User user, String code, Instant claimed) {
        check(user);
        return changed(user, code, db.update("""
                update payout_trial set claimed_at = null
                where tester_id = ? and public_id = ? and status = 'PENDING' and claimed_at = ?
                """, user.getId(), code, Timestamp.from(claimed)));
    }

    @Transactional
    public OperationDetailDTO reject(User user, String code, String reason) {
        check(user);
        return changed(user, code, db.update("""
                update payout_trial set status = 'REJECTED', closed_at = now(), reason = ?
                where tester_id = ? and public_id = ? and status = 'PENDING' and claimed_at is null
                """, reason.strip(), user.getId(), code));
    }

    @Transactional
    public OperationDetailDTO sent(User user, String code, Instant claimed) {
        check(user);
        return changed(user, code, db.update("""
                update payout_trial set status = 'SENT', sent_at = now()
                where tester_id = ? and public_id = ? and status = 'PENDING' and claimed_at = ?
                """, user.getId(), code, Timestamp.from(claimed)));
    }

    @Transactional
    public OperationDetailDTO finish(User user, String code) {
        check(user);
        return changed(user, code, db.update("""
                update payout_trial set status = 'CONFIRMED', closed_at = now()
                where tester_id = ? and public_id = ? and status = 'SENT'
                """, user.getId(), code));
    }

    // Переводим только часы своей пробы к очередной границе, защищаясь от повторного клика.
    @Transactional
    public void advance(User user, String code, int stage) {
        check(user);
        if (stage < 1 || stage > 3) throw PayoutDesk.stale();
        int hours = switch (stage) { case 1 -> 144; case 2 -> 167; default -> 168; };
        changed(user, code, db.update("""
                update payout_trial set approved_at = now() - ? * interval '1 hour', retry_at = now()
                 where tester_id = ? and public_id = ? and status = 'PENDING' and notified = ?
                   and approved_at > now() - ? * interval '1 hour'
                """, hours, user.getId(), code, stage - 1, hours));
    }
}
