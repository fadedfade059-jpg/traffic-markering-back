package ru.trafficmarkering.model.wallet;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
import jakarta.persistence.OrderColumn;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import ru.trafficmarkering.model.User;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Entity
@Table(name = "transfer")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString
public class Transfer {

    public static final Pattern TRON_ADDRESS = Pattern.compile("^T[1-9A-HJ-NP-Za-km-z]{33}$");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @jakarta.persistence.Transient
    private boolean trial;

    @ToString.Exclude
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "transaction_id", nullable = false, unique = true)
    private WalletTransaction transaction;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "network", nullable = false, length = 8, updatable = false)
    private PayoutNetwork network = PayoutNetwork.TRC20;

    @Column(name = "network_fee_kopecks", nullable = false, updatable = false)
    private long networkFeeKopecks;

    /** Историческое имя колонки. Адрес назначения нужно читать вместе с network. */
    @Column(name = "tron_address", length = 64)
    private String tronAddress;

    /** Курс USDT/USD на момент создания заявки (по номиналу — 1): по нему считается сумма в USDT, дальше не меняется */
    @Column(name = "usdt_rate", precision = 19, scale = 6)
    private BigDecimal usdtRate;

    @Builder.Default
    @Column(name = "commission_kopecks", nullable = false)
    private Long commissionKopecks = 0L;

    @Column(name = "tx_id", length = 255)
    private String txId;

    @ToString.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "claimed_by")
    private User claimedBy;

    @Column(name = "claimed_at")
    private Instant claimedAt;

    /** Самая ранняя проверка среди роликов, из которых собрана сумма этой выплаты. */
    @Column(name = "payout_approved_at", updatable = false)
    private Instant payoutApprovedAt;

    @Column(name = "payout_window_hours", updatable = false)
    private Short payoutWindowHours;

    @PrePersist
    void setInitialPayoutWindow() {
        if (transaction != null && transaction.getType() == WalletTransactionType.PAYOUT) {
            payoutWindowHours = PayoutTiming.WINDOW_HOURS;
        }
    }

    public Instant payoutDueAt() {
        if (transaction == null || transaction.getType() != WalletTransactionType.PAYOUT) {
            return null;
        }
        return PayoutTiming.dueAt(transaction.getStatus(), payoutWindowHours, transaction.getCreatedAt(), payoutApprovedAt);
    }

    @Column(name = "finance_comment", columnDefinition = "TEXT")
    private String financeComment;

    @Column(name = "reject_reason", columnDefinition = "TEXT")
    private String rejectReason;

    @ToString.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "processed_by")
    private User processedBy;

    @Builder.Default
    @ToString.Exclude
    @ElementCollection
    @CollectionTable(name = "transfer_proof", joinColumns = @JoinColumn(name = "transfer_id"))
    @OrderColumn(name = "position")
    @Column(name = "file_key", nullable = false, length = 512)
    private List<String> proofKeys = new ArrayList<>();

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private Instant updatedAt;

    public static boolean isTronAddress(String value) {
        return value != null && TRON_ADDRESS.matcher(value).matches();
    }

    public long commission() {
        return commissionKopecks != null ? commissionKopecks : 0L;
    }

    public long transferKopecks() {
        long amount = Math.abs(transaction.amount());
        if (transaction.getType() == WalletTransactionType.PAYOUT) {
            return payoutNetKopecks(amount, commission(), networkFeeKopecks);
        }
        return transaction.getType().chargesCommissionOnTop() ? amount + commission() : amount - commission();
    }

    public static long payoutNetKopecks(long amount, long commission, long networkFee) {
        return amount - commission - networkFee;
    }

    public void send(User actor, String txId, List<String> proofKeys, String comment) {
        attach(txId, proofKeys);
        this.financeComment = comment;
        this.processedBy = actor;
    }

    public void attach(String txId, List<String> proofKeys) {
        this.proofKeys.clear();
        this.proofKeys.addAll(proofKeys);
        this.txId = txId;
        this.sentAt = Instant.now();
    }

    public void confirm() {
        Instant now = Instant.now();
        confirmedAt = now;
        closedAt = now;
    }

    public void confirm(User actor) {
        processedBy = actor;
        confirm();
    }

    public void reject(User actor, String reason) {
        rejectReason = reason;
        processedBy = actor;
        closedAt = Instant.now();
    }

    public void cancel() {
        closedAt = Instant.now();
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && !expiresAt.isAfter(now);
    }

    public void expire() {
        closedAt = Instant.now();
    }
}
