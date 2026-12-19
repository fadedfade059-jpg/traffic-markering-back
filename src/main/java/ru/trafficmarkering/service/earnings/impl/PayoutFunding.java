package ru.trafficmarkering.service.earnings.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.wallet.WalletTransaction;

import java.sql.Timestamp;
import java.time.Instant;

/** Связь между начислениями за ролики и заявками, без отдельного денежного баланса. */
@Component
@RequiredArgsConstructor
class PayoutFunding {
    private final JdbcTemplate db;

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
    Instant reserve(WalletTransaction payout) {
        long left = payout.getBalanceAfterKopecks();
        long before = left - payout.amount();
        Timestamp approved = db.queryForObject("""
                WITH allocated AS (
                    SELECT f.credit_id, sum(f.amount_kopecks) AS used
                    FROM payout_funding f JOIN wallet_transaction p ON p.id = f.payout_id
                    WHERE p.wallet_id = ? AND p.status NOT IN ('CANCELLED','REJECTED')
                    GROUP BY f.credit_id
                ), available AS (
                    SELECT c.id, c.amount_kopecks - coalesce(a.used, 0) AS remaining
                    FROM wallet_transaction c LEFT JOIN allocated a ON a.credit_id = c.id
                    WHERE c.wallet_id = ? AND c.amount_kopecks > 0 AND c.status IN ('DONE','CONFIRMED')
                ), slices AS (
                    SELECT id, remaining, sum(remaining) OVER (ORDER BY id DESC) AS stop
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
