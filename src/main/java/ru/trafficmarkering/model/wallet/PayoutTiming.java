package ru.trafficmarkering.model.wallet;

import java.time.Duration;
import java.time.Instant;

/** Срок отправки выплаты. Дата одобрения остаётся частью истории источников средств. */
public final class PayoutTiming {
    public static final short WINDOW_HOURS = 72;

    /** Для выборок wallet_transaction w join transfer t. Должно совпадать с dueAt. */
    public static final String DUE_SQL = """
            (case when w.status = 'PENDING' or t.payout_window_hours = 72
                  then w.created_at + interval '72 hours'
                  else coalesce(t.payout_approved_at, w.created_at) + interval '168 hours' end)
            """;

    private PayoutTiming() {}

    public static Instant dueFromSubmission(Instant createdAt) {
        return createdAt == null ? null : createdAt.plus(Duration.ofHours(WINDOW_HOURS));
    }

    static Instant dueAt(WalletTransactionStatus status, Short windowHours, Instant createdAt, Instant approvedAt) {
        if (status == WalletTransactionStatus.PENDING || (windowHours != null && windowHours == WINDOW_HOURS)) {
            return dueFromSubmission(createdAt);
        }
        // Ранее отправленные и закрытые выплаты без метки сохраняют первоначальный срок.
        Instant start = approvedAt != null ? approvedAt : createdAt;
        return start == null ? null : start.plus(Duration.ofHours(168));
    }
}
