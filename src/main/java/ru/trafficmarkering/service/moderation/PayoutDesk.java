package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.transfer.PayoutBotDTO;
import ru.trafficmarkering.dto.transfer.TransferSentRequestDTO;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.PayoutTiming;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.transfer.TransferService;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Каждый запрос из Telegram заново проверяет привязку и права. Ни логин, ни список модераторов не дают доступа. */
@Service
@RequiredArgsConstructor
public class PayoutDesk {

    static final int PAGE_SIZE = 6;
    private final JdbcTemplate db;
    private final UserRepository users;
    private final TransferService transfers;
    private final ModerationTelegram telegram;
    private final PayoutTrials trials;

    public PayoutBotDTO bot(User user) {
        boolean linked = Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from payout_chat where user_id = ? and telegram_id > 0
                    and telegram_linked_at is not null)
                """, Boolean.class, user.getId()));
        boolean awaiting = !linked && Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from payout_chat_challenge where user_id = ? and telegram_id is not null
                     and expires_at > now() and attempts < 5)
                """, Boolean.class, user.getId()));
        return new PayoutBotDTO(telegram.username(), linked, trials.enabled(), awaiting);
    }

    Optional<User> finance(long chat) {
        return db.queryForList("""
                select u.id from payout_chat p join users u on u.id = p.user_id
                 where p.telegram_id = ? and p.telegram_linked_at is not null
                   and u.role in ('FINANCE_MANAGER','SUPER_ADMIN','ADMIN')
                """, Long.class, chat).stream().findFirst().flatMap(users::findById);
    }

    User actor(long chat) {
        return finance(chat).orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Привяжите Telegram в разделе «Выплаты» на сайте. Доступ есть у финансиста и администратора."));
    }

    record Card(long id, String code, Instant created, WalletTransactionStatus status, String creator,
                PayoutNetwork network, String address, long amount, long commission, long fee,
                Long owner, String ownerName, Instant claimed, String txId, Instant approved, Instant due) {
        long net() { return Transfer.payoutNetKopecks(amount, commission, fee); }
        boolean trial() { return PayoutTrials.matches(code); }
        String revision() {
            return claimed == null ? "" : Long.toString(claimed.getEpochSecond() * 1_000_000 + claimed.getNano() / 1000, 36);
        }
        void requireOwner(User user, String revision) {
            if (status != WalletTransactionStatus.PENDING || claimed == null || !user.getId().equals(owner)
                    || !revision().equals(revision)) {
                throw stale();
            }
        }
    }

    private static final String CARDS = """
            select w.id, w.public_id, w.created_at, w.status, c.name, t.network, t.tron_address,
                   abs(w.amount_kopecks), t.commission_kopecks, t.network_fee_kopecks, t.claimed_by,
                   f.name, t.claimed_at, t.tx_id, t.payout_approved_at, %s as payout_due_at
              from wallet_transaction w join transfer t on t.transaction_id = w.id
              join wallet a on a.id = w.wallet_id join users c on c.id = a.user_id
              left join users f on f.id = t.claimed_by
             where w.type = 'PAYOUT' and c.id <> ?
               and not exists (select 1 from payout_chat chat where chat.user_id = ? and chat.login_owner = c.id)
            """.formatted(PayoutTiming.DUE_SQL);

    private List<Card> cards(User user, String filter, Object... args) {
        // Администратор также бывает креатором. Свою заявку он видит только в «Мой заработок».
        Object[] params = new Object[args.length + 2];
        params[0] = user.getRole() == Role.ADMIN ? user.getId() : -1L;
        // У чата выплат может быть другой профиль для входа. Его заявки тоже исключаем.
        params[1] = user.getId();
        System.arraycopy(args, 0, params, 2, args.length);
        return db.query(CARDS + filter, (rs, i) -> new Card(rs.getLong(1), rs.getString(2),
                rs.getTimestamp(3).toInstant(), WalletTransactionStatus.valueOf(rs.getString(4)), rs.getString(5),
                PayoutNetwork.valueOf(rs.getString(6)), rs.getString(7), rs.getLong(8), rs.getLong(9),
                rs.getLong(10), rs.getObject(11, Long.class), rs.getString(12),
                rs.getTimestamp(13) == null ? null : rs.getTimestamp(13).toInstant(), rs.getString(14),
                rs.getTimestamp(15) == null ? null : rs.getTimestamp(15).toInstant(),
                rs.getTimestamp("payout_due_at").toInstant()), params);
    }

    List<Card> page(long chat, int page) {
        User user = actor(chat);
        Card demo = trials.active(user);
        long offset = (long) page * PAGE_SIZE - (demo != null && page > 0 ? 1 : 0);
        List<Card> rows = cards(user, """
                 and w.status in ('PENDING','SENT')
                 order by w.status, payout_due_at, w.created_at, w.id limit ? offset ?
                """, PAGE_SIZE + 1, offset);
        if (demo != null && page == 0) rows.addFirst(demo);
        return rows;
    }

    Card card(User user, String code) {
        if (PayoutTrials.matches(code)) return trials.card(user, code);
        return cards(user, " and w.public_id = ?", code).stream().findFirst().orElseThrow(PayoutDesk::stale);
    }

    @Transactional
    public void take(long chat, String code) {
        User user = actor(chat);
        if (PayoutTrials.matches(code)) trials.claim(user, code);
        else {
            card(user, code);
            transfers.claimPayout(user, code);
        }
    }

    @Transactional
    public void release(long chat, String code, String revision) {
        User user = actor(chat);
        Card card = card(user, code);
        card.requireOwner(user, revision);
        if (card.trial()) {
            trials.release(user, code, card.claimed());
            return;
        }
        transfers.releasePayout(user, code, card.claimed());
        db.update("delete from payout_bot_prompt where transaction_id = ?", card.id());
    }

    @Transactional
    public void prompt(long chat, Card card, long messageId) {
        User user = actor(chat);
        if (card.trial()) throw stale();
        card(user, card.code()).requireOwner(user, card.revision());
        db.update("delete from payout_bot_prompt where created_at < now() - interval '24 hours'");
        db.update("""
                insert into payout_bot_prompt (transaction_id, user_id, chat_id, message_id, claimed_at)
                values (?,?,?,?,?)
                on conflict (transaction_id) do update set user_id = excluded.user_id, chat_id = excluded.chat_id,
                    message_id = excluded.message_id, claimed_at = excluded.claimed_at, created_at = now(),
                    confirmation = null, tx_id = null, proof_key = null
                """, card.id(), user.getId(), chat, messageId, Timestamp.from(card.claimed()));
    }

    // Повторная проверка после загрузки в хранилище. Старая кнопка не должна подтвердить новый чек.
    private static final String VALID = """
            from payout_bot_prompt p join wallet_transaction w on w.id = p.transaction_id
            join transfer t on t.transaction_id = w.id
            join payout_chat sp on sp.user_id = p.user_id and sp.telegram_id = p.chat_id
            where p.chat_id = ? and p.user_id = ? and sp.telegram_linked_at <= p.created_at
              and p.created_at > now() - interval '24 hours' and w.status = 'PENDING' and w.type = 'PAYOUT'
              and t.claimed_by = p.user_id and t.claimed_at = p.claimed_at
              and not exists (select 1 from wallet a where a.id = w.wallet_id and a.user_id = sp.login_owner)
            """;

    Optional<String> pending(long chat, long message) {
        return db.queryForList("select w.public_id " + VALID + " and p.message_id = ?", String.class,
                chat, actor(chat).getId(), message).stream().findFirst();
    }

    @Transactional
    public UUID prepare(long chat, long message, String hash, String key) {
        String code = pending(chat, message).orElseThrow(PayoutDesk::stale);
        UUID confirmation = UUID.randomUUID();
        if (db.update("""
                update payout_bot_prompt set confirmation = ?, tx_id = ?, proof_key = ?
                 where chat_id = ? and message_id = ? and transaction_id =
                    (select id from wallet_transaction where public_id = ?)
                """, confirmation, hash, key, chat, message, code) != 1) {
            throw stale();
        }
        return confirmation;
    }

    @Transactional
    public String confirm(long chat, UUID token) {
        User user = actor(chat);
        record Receipt(String code, Instant claimed, String tx, String key) {}
        Receipt receipt = db.query("select w.public_id,p.claimed_at,p.tx_id,p.proof_key " + VALID
                        + " and p.confirmation = ?", (rs, n) -> new Receipt(rs.getString(1),
                        rs.getTimestamp(2).toInstant(), rs.getString(3), rs.getString(4)), chat, user.getId(), token)
                .stream().findFirst().orElseThrow(PayoutDesk::stale);
        // Погашение кода и переход в SENT коммитятся вместе. При отказе любой проверки откатываются оба.
        transfers.markPayoutSent(user, receipt.code(), TransferSentRequestDTO.builder()
                .claimedAt(receipt.claimed()).txId(receipt.tx()).proofKeys(List.of(receipt.key())).build());
        if (db.update("delete from payout_bot_prompt where confirmation = ?", token) != 1) {
            throw stale();
        }
        return receipt.code();
    }

    static ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Карточка устарела. Откройте /payouts и проверьте статус.");
    }
}
