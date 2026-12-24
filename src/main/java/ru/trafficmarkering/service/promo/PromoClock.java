package ru.trafficmarkering.service.promo;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.Wallet;

import java.util.Arrays;

/** Дата первого доступа фиксируется внутри операции баланса или снятия запрета, даже без визитов. */
@Component
@RequiredArgsConstructor
public class PromoClock {
    private final JdbcTemplate db;
    private final CommissionProperties fees;

    @Value("${earnings.min-payout-usd:10}")
    private long minPayoutUsd;

    public boolean eligible(long balance) {
        if (balance < minPayoutUsd * 100L) return false;
        long fee = fees.commissionOf(balance);
        return Arrays.stream(PayoutNetwork.values()).anyMatch(net ->
                Transfer.payoutNetKopecks(balance, fee, net.networkFeeKopecks()) > 0);
    }

    public void onCredit(Wallet wallet) {
        if (wallet.getUser().getRole() != Role.CREATOR || !eligible(wallet.balance())) return;
        record(wallet.getUser().getId(), false);
    }

    public void onUnblock(long userId) {
        // Порядок блокировок совпадает с заявкой на вывод: профиль, затем кошелёк.
        db.query("SELECT balance_kopecks FROM wallet WHERE user_id=? FOR UPDATE",
                (rs, i) -> rs.getLong(1), userId).stream().findFirst().filter(this::eligible)
                .ifPresent(value -> record(userId, true));
    }

    private void record(long userId, boolean unblocked) {
        db.update("""
                INSERT INTO promo_first_access(user_id)
                SELECT u.id FROM users u WHERE u.id=?
                  AND EXISTS (SELECT 1 FROM promo_code c WHERE c.creators AND c.created_at<=u.created_at)
                  AND (? OR NOT EXISTS (SELECT 1 FROM creator_profile p
                       WHERE p.user_id=u.id AND p.trust_level='BLOCKED'))
                ON CONFLICT DO NOTHING
                """, userId, unblocked);
    }
}
