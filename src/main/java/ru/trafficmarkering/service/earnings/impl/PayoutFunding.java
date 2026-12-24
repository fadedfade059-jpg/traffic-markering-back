package ru.trafficmarkering.service.earnings.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.dto.earnings.CreatorWalletDTO;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.wallet.WalletTransaction;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** Состав выплат креаторам и выводов заказчиков. Сам баланс остаётся единым. */
@Component
@RequiredArgsConstructor
public class PayoutFunding {
    private final JdbcTemplate db;

    /** Ноль означает проверенный состав без партнёрских денег. Неполные разбивки исключаем целиком. */
    List<CreatorWalletDTO.ReferralPart> referralParts(long walletId) {
        return db.query("""
                SELECT p.public_id, -p.amount_kopecks AS gross,
                       coalesce(sum(f.amount_kopecks) FILTER (WHERE c.type = 'REFERRAL_REWARD'), 0) AS referral
                FROM wallet_transaction p
                JOIN payout_funding f ON f.payout_id = p.id
                JOIN wallet_transaction c ON c.id = f.credit_id
                WHERE p.wallet_id = ? AND p.type = 'PAYOUT' AND p.amount_kopecks < 0
                  AND p.status IN ('PENDING','SENT','CONFIRMED')
                GROUP BY p.id
                HAVING sum(f.amount_kopecks) = -p.amount_kopecks
                   AND bool_and(c.wallet_id = p.wallet_id AND c.amount_kopecks >= f.amount_kopecks
                       AND ((c.type IN ('REFERRAL_REWARD','EARNING','ADMIN_CREDIT') AND c.status = 'DONE')
                            OR (c.type = 'TOP_UP' AND c.status = 'CONFIRMED')))
                ORDER BY p.created_at DESC, p.id DESC
                """, (rs, row) -> new CreatorWalletDTO.ReferralPart(rs.getString("public_id"),
                rs.getLong("gross"), rs.getLong("referral")), walletId);
    }

    void recordCredit(WalletTransaction credit, Application application) {
        Instant approval = application.getModeratedAt();
        db.update("INSERT INTO earning_source (credit_id, application_id, approved_at) VALUES (?, ?, ?)",
                credit.getId(), application.getId(), approval == null ? null : Timestamp.from(approval));
    }

    /**
     * Вызывается сразу после списания под блокировкой кошелька. Из каждого прихода вычитаем уже
     * закреплённые суммы. Новые остатки накапливаем от последних к первым: самая свежая часть
     * равна остатку после списания, предыдущая часть — именно эта выплата. Так в расчёт не попадут
     * деньги на другие расходы. Отменённые и отклонённые резервы снова доступны.
     */
    public Instant reserve(WalletTransaction payout) {
        long left = payout.getBalanceAfterKopecks();
        long before = left - payout.amount();
        Timestamp approved = db.queryForObject("""
                WITH allocated AS (
                    SELECT f.credit_id, sum(f.amount_kopecks) AS used
                    FROM payout_funding f JOIN wallet_transaction p ON p.id = f.payout_id
                    WHERE p.wallet_id = ? AND p.status NOT IN ('CANCELLED','REJECTED')
                    GROUP BY f.credit_id
                ), available AS (
                    -- RELEASE возвращает прежде зарезервированный бюджет, не создавая новый источник.
                    -- Пополнение появляется в балансе после подтверждения, иногда позже нового бонуса.
                    SELECT c.id, c.amount_kopecks - coalesce(a.used, 0) AS remaining,
                           coalesce(t.confirmed_at, c.created_at) AS available_at
                    FROM wallet_transaction c LEFT JOIN allocated a ON a.credit_id = c.id
                    LEFT JOIN transfer t ON t.transaction_id = c.id AND c.type = 'TOP_UP'
                    WHERE c.wallet_id = ? AND c.amount_kopecks > 0 AND c.status IN ('DONE','CONFIRMED')
                      AND c.type <> 'RELEASE'
                ), slices AS (
                    SELECT id, remaining, sum(remaining) OVER (ORDER BY available_at DESC, id DESC) AS stop
                    FROM available WHERE remaining > 0
                ), reserved AS (
                    INSERT INTO payout_funding(payout_id, credit_id, amount_kopecks)
                    SELECT ?, id, least(stop, ?) - greatest(stop - remaining, ?)
                    FROM slices WHERE stop > ? AND stop - remaining < ?
                    RETURNING credit_id
                )
                SELECT min(s.approved_at) FROM reserved r JOIN earning_source s ON s.credit_id = r.credit_id
                """, Timestamp.class, payout.getWallet().getId(), payout.getWallet().getId(),
                payout.getId(), before, left, left, before);
        return approved == null ? null : approved.toInstant();
    }
}
