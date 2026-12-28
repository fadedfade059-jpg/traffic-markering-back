package ru.trafficmarkering.dto.moderation;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.moderation.ModerationAssignment;
import ru.trafficmarkering.model.moderation.ModerationAssignment.Status;

import java.time.Instant;

@Schema(description = "Статус тестовой заявки. Все суммы расчётные, деньги не перемещаются")
public record ModerationTrialDTO(long id, String publicId, String moderatorUsername, String campaignTitle,
                                 String videoUrl, Long views, long payoutKopecks, String status,
                                 Integer payoutReductionPercent, String reason, Instant createdAt) {
    public static ModerationTrialDTO from(ModerationAssignment assignment) {
        var trial = assignment.getTrial();
        String status = switch (assignment.getStatus()) {
            case ACTIVE -> assignment.getMessageId() == null ? "SENDING" : "DELIVERED";
            case DECIDED -> assignment.getDecision().name();
            default -> assignment.getStatus().name();
        };
        boolean decided = assignment.getStatus() == Status.DECIDED;
        String reason = assignment.getStatus() == Status.FAILED
                ? "Не удалось доставить карточку. Откройте бот, нажмите /start и повторите подачу."
                : decided ? assignment.getReason() : null;
        return new ModerationTrialDTO(assignment.getId(), assignment.getApplicationPublicId(),
                assignment.getModerator().getUsername(), trial.campaignTitle(), trial.videoUrl(), trial.views(),
                assignment.trialPayout(), status, decided ? assignment.getPayoutReductionPercent() : null,
                reason, assignment.getAssignedAt());
    }
}
