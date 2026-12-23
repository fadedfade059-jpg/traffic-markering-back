package ru.trafficmarkering.model.wallet;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class PayoutTimingTest {
    // Вечер пятницы. Выходные и смена календарного дня не сдвигают срок.
    private static final Instant SUBMITTED = Instant.parse("2026-03-27T18:17:00Z");
    private static final Instant APPROVED = SUBMITTED.minus(Duration.ofHours(160));

    @Test
    void pendingAndNewlyPersistedPayoutsCountFromSubmissionEvenAfterClosing() {
        var transaction = WalletTransaction.builder().type(WalletTransactionType.PAYOUT)
                .createdAt(SUBMITTED).status(WalletTransactionStatus.PENDING).build();
        var transfer = Transfer.builder().transaction(transaction).payoutApprovedAt(APPROVED).build();
        Instant deadline = Instant.parse("2026-03-30T18:17:00Z");
        assertThat(transfer.payoutDueAt()).isEqualTo(deadline);
        transfer.setInitialPayoutWindow();
        assertThat(transfer.getPayoutWindowHours()).isEqualTo((short) 72);
        transaction.setStatus(WalletTransactionStatus.SENT);
        assertThat(transfer.payoutDueAt()).isEqualTo(deadline);
        transaction.setStatus(WalletTransactionStatus.CONFIRMED);
        assertThat(transfer.payoutDueAt()).isEqualTo(deadline);
        assertThat(transfer.getPayoutApprovedAt()).isEqualTo(APPROVED);
    }

    @Test
    void oldArchiveRetainsBothOriginalDeadlineRules() {
        var transaction = WalletTransaction.builder().type(WalletTransactionType.PAYOUT)
                .createdAt(SUBMITTED).status(WalletTransactionStatus.SENT).build();
        var transfer = Transfer.builder().transaction(transaction).payoutApprovedAt(APPROVED).build();
        assertThat(transfer.payoutDueAt()).isEqualTo(APPROVED.plus(Duration.ofHours(168)));
        transaction.setStatus(WalletTransactionStatus.CONFIRMED);
        assertThat(transfer.payoutDueAt()).isEqualTo(APPROVED.plus(Duration.ofHours(168)));
        transfer.setPayoutApprovedAt(null);
        assertThat(transfer.payoutDueAt()).isEqualTo(SUBMITTED.plus(Duration.ofHours(168)));
    }

    @Test
    void noInventedSubmissionDateOrDeadlineForOtherTransfers() {
        var transaction = WalletTransaction.builder().type(WalletTransactionType.PAYOUT)
                .status(WalletTransactionStatus.PENDING).build();
        var transfer = Transfer.builder().transaction(transaction).payoutApprovedAt(APPROVED).build();
        assertThat(transfer.payoutDueAt()).isNull();
        transaction.setCreatedAt(SUBMITTED);
        transaction.setType(WalletTransactionType.WITHDRAWAL);
        transfer.setInitialPayoutWindow();
        assertThat(transfer.getPayoutWindowHours()).isNull();
        assertThat(transfer.payoutDueAt()).isNull();
    }
}
