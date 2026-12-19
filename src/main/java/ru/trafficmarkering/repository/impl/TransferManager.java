package ru.trafficmarkering.repository.impl;

import lombok.AllArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;
import ru.trafficmarkering.repository.GetterTransfer;
import ru.trafficmarkering.repository.SaverTransfer;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Component
@AllArgsConstructor
@Log4j2
class TransferManager implements GetterTransfer, SaverTransfer {

    private final TransferRepo transferRepo;

    private static String normalizedTxId(String txId) {
        return txId.strip().replaceFirst("(?i)^0x", "");
    }

    @Override
    public boolean payoutTxUsedForUpdate(String txId) {
        if (txId == null || txId.isBlank()) return false;
        try {
            String normalized = normalizedTxId(txId);
            transferRepo.lockTxId(normalized);
            return transferRepo.payoutTxUsed(normalized);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public Optional<Transfer> getByTransactionId(Long transactionId) {
        if (transactionId == null) {
            return Optional.empty();
        }
        try {
            return transferRepo.findByTransactionId(transactionId);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public List<Transfer> getByTransactionIds(Collection<Long> transactionIds) {
        if (transactionIds == null || transactionIds.isEmpty()) {
            return List.of();
        }
        try {
            return transferRepo.findAllByTransactionIdIn(transactionIds);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public List<Transfer> getOverdue(WalletTransactionType type, WalletTransactionStatus status, Instant now) {
        try {
            return transferRepo.findOverdue(type, status, now);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public List<Transfer> getWithoutUsdtRate(Collection<WalletTransactionStatus> statuses) {
        try {
            return transferRepo.findWithoutUsdtRate(statuses);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public List<Transfer> getCreditedByTxIdForUpdate(String txId) {
        if (txId == null || txId.isBlank()) {
            return List.of();
        }
        try {
            String normalized = normalizedTxId(txId);
            transferRepo.lockTxId(normalized);
            return transferRepo.findByTxId(normalized,
                    List.of(WalletTransactionType.TOP_UP, WalletTransactionType.ADMIN_CREDIT),
                    List.of(WalletTransactionStatus.REJECTED, WalletTransactionStatus.CANCELLED));
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }

    @Override
    public Transfer save(Transfer transfer) {
        try {
            return transferRepo.saveAndFlush(transfer);
        } catch (Exception e) {
            log.error(e);
            throw new RuntimeException("Database exception", e);
        }
    }
}
