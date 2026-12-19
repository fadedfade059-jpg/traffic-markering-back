package ru.trafficmarkering.repository;

import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface GetterTransfer {

    boolean payoutTxUsedForUpdate(String txId);

    Optional<Transfer> getByTransactionId(Long transactionId);

    List<Transfer> getByTransactionIds(Collection<Long> transactionIds);

    List<Transfer> getOverdue(WalletTransactionType type, WalletTransactionStatus status, Instant now);

    List<Transfer> getWithoutUsdtRate(Collection<WalletTransactionStatus> statuses);

    /**
     * Пополнения и ручные зачисления с этим номером транзакции (без учёта регистра), которые не отклонены и не отменены
     * (просроченное пополнение финансист ещё может подтвердить).
     *
     * <p>Сначала берёт блокировку на сам номер транзакции до конца текущей транзакции БД, поэтому вызывать только
     * внутри {@code @Transactional}. Два зачисления одного перевода идут по очереди: второе ждёт, пока первое
     * закоммитится, и уже видит его.
     */
    List<Transfer> getCreditedByTxIdForUpdate(String txId);
}
