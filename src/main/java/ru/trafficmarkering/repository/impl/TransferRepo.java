package ru.trafficmarkering.repository.impl;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
interface TransferRepo extends JpaRepository<Transfer, Long> {

    @Query(value = """
            select exists(select 1 from transfer t join wallet_transaction w on t.transaction_id = w.id
              where w.type in ('PAYOUT','WITHDRAWAL') and t.tx_id is not null
                and w.status not in ('REJECTED','CANCELLED')
                and regexp_replace(lower(trim(t.tx_id)), '^0x', '') = lower(:txId))
            """, nativeQuery = true)
    boolean payoutTxUsed(@Param("txId") String txId);

    @Query("select t from Transfer t left join fetch t.claimedBy left join fetch t.processedBy where t.transaction.id = :transactionId")
    Optional<Transfer> findByTransactionId(@Param("transactionId") Long transactionId);

    @Query("select t from Transfer t left join fetch t.claimedBy where t.transaction.id in :transactionIds")
    List<Transfer> findAllByTransactionIdIn(@Param("transactionIds") Collection<Long> transactionIds);

    @Query("select t from Transfer t join fetch t.transaction tx "
            + "where tx.type = :type and tx.status = :status and t.expiresAt <= :now")
    List<Transfer> findOverdue(@Param("type") WalletTransactionType type,
                               @Param("status") WalletTransactionStatus status,
                               @Param("now") Instant now);

    @Query("select t from Transfer t join t.transaction tx where t.usdtRate is null and tx.status in :statuses")
    List<Transfer> findWithoutUsdtRate(@Param("statuses") Collection<WalletTransactionStatus> statuses);

    @Query("select t from Transfer t join fetch t.transaction tx where "
            + "lower(trim(t.txId)) in (lower(:txId), concat('0x', lower(:txId))) "
            + "and tx.type in :types and tx.status not in :closed")
    List<Transfer> findByTxId(@Param("txId") String txId,
                              @Param("types") Collection<WalletTransactionType> types,
                              @Param("closed") Collection<WalletTransactionStatus> closed);

    /**
     * Advisory-блокировка на номер транзакции (без учёта регистра) до конца текущей транзакции БД.
     * pg_advisory_xact_lock возвращает void, поэтому выбираем единицу из вызова: так результат читается как число.
     */
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtext(lower(:txId)))", nativeQuery = true)
    Integer lockTxId(@Param("txId") String txId);
}
