package ru.trafficmarkering.service.partner;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;

import java.math.BigInteger;

/** Часть комиссии Offer, заработанная на внешних пополнениях или на работе с роликами. */
@Component
@RequiredArgsConstructor
public class ReferralFunding {
    private final JdbcTemplate db;

    public long eligibleCommission(WalletTransaction source, Transfer transfer) {
        if (source.getStatus() != WalletTransactionStatus.CONFIRMED || source.getId() == null
                || transfer.isTrial() || transfer.commission() <= 0
                || transfer.getTransaction() == null || !source.getId().equals(transfer.getTransaction().getId())) {
            return 0L;
        }
        Role role = source.getWallet().getUser().invitationRole();
        if (source.getType() == WalletTransactionType.TOP_UP) {
            return role == Role.CUSTOMER && source.amount() > 0 ? transfer.commission() : 0L;
        }
        boolean creator = source.getType() == WalletTransactionType.PAYOUT && role == Role.CREATOR;
        boolean customer = source.getType() == WalletTransactionType.WITHDRAWAL && role == Role.CUSTOMER;
        if ((!creator && !customer) || source.amount() >= 0) {
            return 0L;
        }

        // NULL означает отсутствие разбивки. Ноль означает, что весь вывод состоит из поступлений
        // без права на долю, например REFERRAL_REWARD или ADMIN_CREDIT. Их по-прежнему можно вывести.
        Long eligible = db.queryForObject("""
                SELECT CASE WHEN count(*) > 0 THEN coalesce(sum(f.amount_kopecks) FILTER (
                    WHERE (? AND c.type = 'EARNING' AND c.status = 'DONE' AND s.application_id IS NOT NULL)
                       OR (? AND c.type = 'TOP_UP' AND c.status = 'CONFIRMED')
                ), 0) END
                FROM payout_funding f JOIN wallet_transaction c ON c.id = f.credit_id
                LEFT JOIN earning_source s ON s.credit_id = f.credit_id
                WHERE f.payout_id = ? AND c.wallet_id = ?
                """, Long.class, creator, customer, source.getId(), source.getWallet().getId());
        if (eligible == null) {
            // До появления разбивки открытый вывод заказчика мог быть создан только с баланса.
            // Сохраняем прежнюю базу, если его тогда пополняли исключительно внешними платежами.
            return customer && onlyExternalFundsBefore(source) ? transfer.commission() : 0L;
        }

        long gross = -source.amount();
        if (eligible <= 0 || eligible > gross) {
            return 0L;
        }
        // Сетевая плата хранится отдельно. Фиксированную при создании комиссию распределяем
        // пропорционально составу выплаты, округляя вниз до цента без переполнения long.
        return BigInteger.valueOf(transfer.commission()).multiply(BigInteger.valueOf(eligible))
                .divide(BigInteger.valueOf(gross)).longValueExact();
    }

    private boolean onlyExternalFundsBefore(WalletTransaction withdrawal) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT NOT EXISTS (
                    SELECT 1 FROM wallet_transaction c
                    WHERE c.wallet_id = ? AND c.id < ? AND c.amount_kopecks > 0
                      AND c.status IN ('DONE','CONFIRMED') AND c.type NOT IN ('TOP_UP','RELEASE')
                )
                """, Boolean.class, withdrawal.getWallet().getId(), withdrawal.getId()));
    }
}
