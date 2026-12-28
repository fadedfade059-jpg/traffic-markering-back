package ru.trafficmarkering.model.moderation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.util.PayoutCalculator;

import java.time.Instant;
import java.util.UUID;

/** Заявка на модерации у конкретного менеджера: одна активная на менеджера и на ролик */
@Entity
@Table(name = "moderation_assignment")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ModerationAssignment {

    public enum Status {
        /** У менеджера, ждёт решения */
        ACTIVE,
        /** Менеджер принял или отклонил */
        DECIDED,
        /** Менеджер передал ролик без решения. В статистику просрочек не входит. */
        SKIPPED,
        /** Время вышло — заявка ушла следующему */
        EXPIRED,
        /** Ролик решили мимо бота (на сайте) или удалили, либо менеджера убрали из списка */
        CANCELLED,
        /** Не удалось доставить в Telegram */
        FAILED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Одна правка на версию, даже если подтверждение пришло одновременно с отменой или тайм-аутом. */
    @Version
    private Long version;

    @Column(name = "trial_owner_id")
    private Long trialOwnerId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private ModerationTrial trial;

    public boolean isTrial() {
        return trial != null;
    }

    /** null — тест или отклик удалён; publicId остаётся для истории */
    @Column(name = "application_id")
    private UUID applicationId;

    @Column(name = "application_public_id", nullable = false, length = 16)
    private String applicationPublicId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "moderator_id", nullable = false)
    private Moderator moderator;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private ApplicationStatus decision;

    @Column(columnDefinition = "TEXT")
    private String reason;

    @Builder.Default
    @Column(name = "awaiting_reason", nullable = false)
    private boolean awaitingReason = false;

    /** Один активный запрос на заявку: причина отказа (awaitingReason) или снижение. */
    @Column(name = "reduction_prompt_id")
    private Long inputPromptId;

    @Column(name = "reduction_reply_id")
    private Long reductionReplyId;

    @Column(name = "reduction_work_id")
    private UUID reductionWorkId;

    @Column(name = "reduction_video_amount")
    private Long reductionVideoAmount;

    @Column(name = "reduction_series_amount")
    private Long reductionSeriesAmount;

    @Column(name = "payout_reduction_percent")
    private Integer payoutReductionPercent;

    @Column(name = "chat_id")
    private Long chatId;

    @Column(name = "message_id")
    private Long messageId;

    @Column(name = "with_video")
    private Boolean withVideo;

    @Column(name = "video_file_id", length = 256)
    private String videoFileId;

    /** Совпадает с messageId для встроенной записи. У старых карточек это id отдельного сообщения. */
    @Column(name = "stats_message_id")
    private Long statsMessageId;

    public Long separateStatsMessageId() {
        return statsMessageId != null && !statsMessageId.equals(messageId) ? statsMessageId : null;
    }

    /** file_id записи статистики в Telegram: следующему менеджеру не качаем заново */
    @Column(name = "stats_file_id", length = 256)
    private String statsFileId;

    @Column(name = "assigned_at", nullable = false)
    private Instant assignedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    /** Поле снижения до подтверждения — черновик, не показываем его как итог. */
    public long trialPayout() {
        if (status != Status.DECIDED) {
            return trial.payoutKopecks();
        }
        return decision == ApplicationStatus.APPROVED
                ? PayoutCalculator.afterReduction(trial.payoutKopecks(), payoutReductionPercent) : 0L;
    }

    public boolean active() {
        return status == Status.ACTIVE;
    }

    public void resetInput() {
        awaitingReason = false;
        inputPromptId = null;
        reductionReplyId = null;
        reductionWorkId = null;
        reductionVideoAmount = null;
        reductionSeriesAmount = null;
        payoutReductionPercent = null;
        reason = null;
    }

    public void close(Status status, Instant now) {
        resetInput();
        this.status = status;
        this.closedAt = now;
    }
}
