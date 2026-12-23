package ru.trafficmarkering.service.application.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.file.PresignUploadResponseDTO;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.service.application.ApplicationRevisionSubmitted;
import ru.trafficmarkering.service.storage.RevisionRecordingStorage;

import java.sql.Timestamp;
import java.time.Instant;

/** Все изменения истории выполняются в той же транзакции, что и изменение заблокированного отклика. */
@Component
@RequiredArgsConstructor
class ApplicationRevisions {
    private final JdbcClient jdbc;
    private final RevisionRecordingStorage recordings;
    private final ApplicationEventPublisher events;

    void request(Application work, String reason) {
        int round = Math.incrementExact(work.getRevisionCount());
        Instant now = Instant.now();
        jdbc.sql("""
                insert into application_revision (application_id, revision_count, requested_at, reason, previous_recording_key)
                values (?, ?, ?, ?, ?)
                """).params(work.getId(), round, Timestamp.from(now), reason, work.getStatsRecordingKey()).update();
        work.setRevisionCount(round);
        work.setRevisionRequestedAt(now);
        work.setRevisionReason(reason);
    }

    PresignUploadResponseDTO presign(Application work, String contentType) {
        return recordings.presign(work.getId(), work.getRevisionCount(), contentType);
    }

    void submit(Application work, String uploadKey) {
        String recording = recordings.accept(work.getId(), work.getRevisionCount(), uploadKey);
        int changed = jdbc.sql("""
                update application_revision set submitted_at = clock_timestamp(), new_recording_key = ?
                where application_id = ? and revision_count = ? and submitted_at is null
                    and previous_recording_key is not distinct from ?
                """).params(recording, work.getId(), work.getRevisionCount(), work.getStatsRecordingKey()).update();
        if (changed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Запрос на доработку изменился. Обновите заявку");
        }
        work.setStatsRecordingKey(recording);
        work.setRevisionRequestedAt(null);
        work.setRevisionReason(null);
        events.publishEvent(new ApplicationRevisionSubmitted(work.getId()));
    }
}
