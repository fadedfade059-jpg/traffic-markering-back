package ru.trafficmarkering.service.moderation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.service.moderation.PayoutDesk.Card;
import ru.trafficmarkering.util.MoneyUtil;

import java.math.BigInteger;
import java.net.URI;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

/** Только открытие формы перевода. Ключи и подпись транзакции остаются в приложении финансиста. */
@Service
public class PayoutWalletLinks {
    public static final String PATH = "/api/public/payout-wallet/";
    private static final String TRUST = "https://link.trustwallet.com/send?asset=";
    private static final String TRON_USDT = "c195_tTR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";
    private static final String BSC_USDT = "c20000714_t0x55d398326f99059fF775485246999027B3197955";
    private static final String TON_USDT = "EQCxE6mUtQJKFnGfaROTKOt1lZbDiiX1kCixRv7Nw2Id_sDs";

    private final JdbcTemplate db;
    private final PayoutDesk desk;
    private final ModerationTelegram telegram;
    private final boolean production;

    public PayoutWalletLinks(JdbcTemplate db, PayoutDesk desk, ModerationTelegram telegram,
                             @Value("${RAILWAY_ENVIRONMENT_NAME:}") String environment) {
        this.db = db;
        this.desk = desk;
        this.telegram = telegram;
        this.production = "production".equals(environment);
    }

    /** Новая подготовка заменяет предыдущую. Уже приложенный чек блокирует новый запуск кошелька. */
    @Transactional
    public Optional<String> issue(long chat, Card card) {
        var user = desk.actor(chat);
        card.requireOwner(user, card.revision());
        destination(card.network(), card.address(), card.net());
        if (!production) return Optional.empty();
        URI base = URI.create(telegram.webhookUrl());
        if (!"https".equals(base.getScheme()) || base.getHost() == null) throw PayoutDesk.stale();
        UUID key = UUID.randomUUID();
        db.update("delete from payout_wallet_ticket where issued_at < now() - interval '2 minutes'");
        if (db.update("""
                insert into payout_wallet_ticket (transaction_id,token,user_id,chat_id,claimed_at)
                select w.id, ?, t.claimed_by, ?, t.claimed_at
                from wallet_transaction w join transfer t on t.transaction_id = w.id
                where w.id = ? and w.type = 'PAYOUT' and w.status = 'PENDING'
                  and t.claimed_by = ? and t.claimed_at = ?
                  and not exists (select 1 from payout_bot_prompt p where p.transaction_id = w.id
                      and p.claimed_at = t.claimed_at and p.proof_key is not null)
                on conflict(transaction_id) do update set token = excluded.token, user_id = excluded.user_id,
                    chat_id = excluded.chat_id, claimed_at = excluded.claimed_at, issued_at = now()
                """, key, chat, card.id(), user.getId(), Timestamp.from(card.claimed())) != 1) {
            throw PayoutDesk.stale();
        }
        return Optional.of(base.resolve(PATH + key).toString());
    }

    @Transactional
    public Optional<URI> consume(UUID key) {
        if (!production) return Optional.empty();
        return db.query("""
                delete from payout_wallet_ticket l using wallet_transaction w, transfer t, users u, payout_chat sp
                 where l.token = ? and l.issued_at > now() - interval '2 minutes'
                   and w.id = l.transaction_id and w.type = 'PAYOUT' and w.status = 'PENDING'
                   and t.transaction_id = w.id and t.claimed_by = l.user_id and t.claimed_at = l.claimed_at
                   and u.id = l.user_id and (u.role in ('FINANCE_MANAGER','SUPER_ADMIN')
                       or (u.role = 'ADMIN' and exists (
                           select 1 from wallet a where a.id = w.wallet_id and a.user_id <> u.id)))
                   and sp.user_id = u.id and sp.telegram_id = l.chat_id and sp.telegram_linked_at <= l.issued_at
                   and not exists (select 1 from wallet a where a.id = w.wallet_id and a.user_id = sp.login_owner)
                   and not exists (select 1 from payout_bot_prompt p where p.transaction_id = w.id
                       and p.claimed_at = t.claimed_at and p.proof_key is not null)
                 returning t.network, t.tron_address, abs(w.amount_kopecks) - t.commission_kopecks - t.network_fee_kopecks
                """, (rs, i) -> destination(PayoutNetwork.valueOf(rs.getString(1)), rs.getString(2),
                rs.getLong(3)), key).stream().findFirst();
    }

    static URI destination(PayoutNetwork network, String address, long net) {
        if (net <= 0 || !network.validAddress(address)) throw PayoutDesk.stale();
        // Tonkeeper принимает microUSDT (6 знаков), Trust Wallet — сумму в единицах токена.
        if (network == PayoutNetwork.TON) {
            return URI.create("https://app.tonkeeper.com/transfer/" + address.replace('+', '-').replace('/', '_')
                    + "?jetton=" + TON_USDT + "&amount=" + BigInteger.valueOf(net).multiply(BigInteger.valueOf(10_000)));
        }
        String asset = switch (network) {
            case TRC20 -> TRON_USDT;
            case BEP20 -> BSC_USDT;
            default -> throw PayoutDesk.stale();
        };
        return URI.create(TRUST + asset + "&address=" + address + "&amount=" + MoneyUtil.kopecksToString(net));
    }
}
