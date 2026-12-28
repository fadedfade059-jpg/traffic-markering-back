package ru.trafficmarkering.service.moderation;

import ru.trafficmarkering.brand.BrandBilling;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.moderation.ModerationAssignment;
import ru.trafficmarkering.util.MoneyUtil;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/**
 * Карточка ролика в боте модерации. Подпись к видео в Telegram — не больше 1024 символов,
 * считаем длину видимого текста, сохраняя срок ответа и решение.
 */
final class ModerationCard {

    static final int CAPTION_LIMIT = 1024;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    /** Причины отказа одной кнопкой; креатор видит текст причины */
    static final List<String> REASONS = List.of(
            "Нет рекламной интеграции",
            "Не соответствует требованиям кампании",
            "Ролик недоступен или удалён",
            "Ролик выложен не с аккаунта креатора",
            "Низкое качество ролика",
            "Запрещённый контент",
            "На записи не видны профиль и статистика ролика");

    record History(long approved, long rejected, long reduced) {
    }

    private static final DateTimeFormatter PROOF_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");

    record ManualProof(Instant capturedAt, Instant videoPublishedAt, String videoKey,
                       UUID applicationId, UUID proofVersion) {
    }

    /** Всё, что нужно для подписи, — снимается в транзакции, дальше работаем без JPA */
    record Data(String publicId, String campaignTitle, String memo, String creatorName, String platform,
                String videoUrl, String contentTopic, Long rateKopecks, FraudStatus fraudStatus, int fraudScore,
                String statsRecordingKey, Long views, long payout, boolean conditionalBonuses, History history,
                boolean trial, String originalUrl, ManualProof proof, boolean brand) {

        static Data trial(ModerationAssignment assignment, History history) {
            var sample = assignment.getTrial();
            return new Data(assignment.getApplicationPublicId(), sample.campaignTitle(), sample.memo(),
                    "Тестовый креатор", sample.platform().getDescription(), sample.videoUrl(), sample.contentTopic(),
                    sample.rateKopecks(), null, 0, sample.statsRecordingKey(), sample.views(), assignment.trialPayout(),
                    false, history, true, null, null, false);
        }

        static Data of(Application application, long payout, History history) {
            return of(application, payout, history, null, null);
        }

        static Data of(Application application, long payout, History history, String originalUrl,
                       BrandBilling.ModerationItem item) {
            Campaign campaign = application.getCampaign();
            boolean snapshot = application.submittedBySnapshot();
            Long views = application.getViews();
            if (snapshot && application.getBillingSnapshot() != null) {
                views = application.getBillingSnapshot().totalViews();
            } else if (!snapshot && application.getViewsSyncedAt() == null && application.totalViews() == 0) {
                views = null;
            }
            String memo = campaign.getModerationMemo();
            ManualProof proof = null;
            // A legacy application may still refer to a mutable or unrelated upload.
            boolean brand = application.isBrandSubmission();
            String recording = brand ? null : application.getStatsRecordingKey();
            if (brand) {
                var measurement = application.getBillingSnapshot();
                if (measurement != null && measurement.getSource() == ViewSource.MANUAL && item != null) {
                    if (!item.legacyProofRequired() && item.proofVersion() != null
                            && item.effectiveProofKey() != null && !item.effectiveProofKey().isBlank()) {
                        recording = item.effectiveProofKey();
                    }
                    proof = new ManualProof(measurement.getCapturedAt(), application.getVideoPublishedAt(),
                            application.getVideoKey(), application.getId(), recording == null ? null : item.proofVersion());
                    views = measurement.getViews();
                    if (recording == null && item.proofIssue() != null && !item.proofIssue().isBlank())
                        memo = item.proofIssue() + (memo == null || memo.isBlank() ? "" : "\n" + memo);
                } else if (application.getComment() != null) {
                    memo = application.getComment() + (memo == null || memo.isBlank() ? "" : "\n" + memo);
                }
            }
            return new Data(application.getPublicId(), campaign.getTitle(), memo,
                    application.getCreator().getName(),
                    application.getPlatform() != null ? application.getPlatform().getDescription() : null,
                    application.getVideoUrl(), application.getContentTopic(),
                    snapshot ? application.reservedRate() : application.rateFor(campaign),
                    application.fraudStatus(), application.fraudScoreValue(), recording,
                    views, payout, snapshot && application.reservedRate() > application.creditableRate(), history, false,
                    originalUrl, proof, brand);
        }
    }

    private ModerationCard() {
    }

    /** Какие вложения действительно доступны в самой карточке. */
    enum Media {
        BOTH, VIDEO, RECORDING, LINKS;

        boolean hasVideo() {
            return this == BOTH || this == VIDEO;
        }

        boolean hasRecording() {
            return this == BOTH || this == RECORDING;
        }
    }

    static String text(Data data, Instant expiresAt, ZoneOffset offset, Media media, String statsUrl) {
        String deadline = "\n⏳ Ответьте до " + TIME.format(expiresAt.atOffset(offset))
                + (data.trial() ? " — потом тест завершится." : " — потом заявка уйдёт другому менеджеру.");
        return render(data, media, statsUrl, deadline, true);
    }

    static String closed(Data data, Media media, String verdict) {
        return render(data, media, null, "\n" + verdict, false);
    }

    private static String render(Data data, Media media, String statsUrl, String footer, boolean pending) {
        StringBuilder head = new StringBuilder();
        if (data.trial()) {
            head.append("🧪 <b>ТЕСТ · Без начислений</b>\n");
        }
        head.append("🎬 <b>Ролик на модерацию</b> · <code>").append(escape(data.publicId())).append("</code>\n");
        head.append("Кампания: <b>").append(escape(shorten(data.campaignTitle(), 80))).append("</b>\n");
        head.append("Креатор: ").append(escape(shorten(data.creatorName(), 48)));
        if (data.platform() != null) {
            head.append(" · ").append(escape(data.platform()));
        }
        head.append('\n');
        if (data.contentTopic() != null || (data.rateKopecks() != null && data.rateKopecks() > 0)) {
            List<String> parts = new ArrayList<>();
            if (data.contentTopic() != null && data.proof() == null) {
                parts.add("Тематика: " + escape(shorten(data.contentTopic(), 64)));
            }
            if (data.rateKopecks() != null && data.rateKopecks() > 0) {
                parts.add(MoneyUtil.formatRubles(data.rateKopecks()) + " за 1000");
            }
            head.append(String.join(" · ", parts)).append('\n');
        }
        if (data.views() == null && (pending || data.trial())) {
            head.append("Просмотры и выплата: нет замера\n");
        } else {
            if (data.views() != null) {
                head.append("Просмотры: <b>").append(String.format(java.util.Locale.US, "%,d", data.views())
                        .replace(',', '\u00a0')).append("</b> · ");
            }
            head.append(pending ? "При одобрении: " : data.trial() ? "Расчёт: " : "Начислено: ");
            if (data.conditionalBonuses()) {
                head.append("до ");
            }
            head.append("<b>").append(MoneyUtil.formatRubles(data.payout())).append("</b>");
            if (data.conditionalBonuses()) {
                head.append(" с надбавками");
            }
            head.append('\n');
        }
        if (data.history() != null && data.proof() == null) {
            head.append("История креатора: ").append(data.history().approved()).append(" одобрено · ")
                    .append(data.history().rejected()).append(" отклонено · ")
                    .append(data.history().reduced()).append(" со снижением\n");
        }
        if (data.fraudStatus() != null && data.fraudStatus() != FraudStatus.CLEAN && data.fraudStatus() != FraudStatus.VERIFIED) {
            head.append("⚠️ Антифрод: ").append(escape(data.fraudStatus().getDescription()))
                    .append(" (").append(data.fraudScore()).append(")\n");
        }
        if (data.videoUrl() != null) {
            head.append(link(data.videoUrl(), media.hasVideo() ? "Ролик на площадке" : "▶️ Открыть ролик"));
            if (pending && !media.hasVideo()) {
                head.append(" — видео не удалось загрузить в Telegram");
            }
            head.append('\n');
        }
        if (pending && data.originalUrl() != null) {
            head.append(link(data.originalUrl(), "Сверить с оригиналом")).append('\n');
        }
        if (media == Media.BOTH) {
            head.append("🎬 1 — ролик · 2 — запись экрана\n");
        } else if (media == Media.RECORDING) {
            head.append("📊 Вложение — запись экрана\n");
        } else if (statsUrl != null && data.statsRecordingKey() != null) {
            head.append("📊 ").append(link(statsUrl, "Открыть запись экрана")).append(" · ссылка на час\n");
        }
        if (pending && data.proof() != null) {
            ManualProof proof = data.proof();
            head.append("⚠️ <b>Ручной замер</b>\n")
                    .append("Публикация · ").append(proofTime(proof.videoPublishedAt())).append('\n')
                    .append("Фиксация · ").append(proofTime(proof.capturedAt())).append('\n')
                    .append(proof.proofVersion() == null
                            ? "Нужна исходная запись. Дождитесь архива, оставьте заявку на проверке.\n"
                            : "В кабинете сверьте по записи время фиксации, число просмотров, аккаунт, гео и возраст.\n")
                    .append("Нужен первичный архив с ID и временем до секунды. Одних минут мало. ")
                    .append("Более поздние показания не принимаются. Не указывайте дату задним числом.\n");
            String key = proof.videoKey() == null || proof.videoKey().isBlank() ? "нет данных" : proof.videoKey();
            head.append("ID ролика · <code>");
            int room = CAPTION_LIMIT - visibleLength(head + "</code>\n" + footer);
            head.append(escape(shorten(key, Math.max(1, room)))).append("</code>\n");
        } else if (pending && data.statsRecordingKey() != null) {
            head.append("Сверьте аккаунт, просмотры, гео и возраст.\n");
        }

        if (data.memo() != null && !data.memo().isBlank()) {
            String label = "\n📌 Памятка\n";
            int room = CAPTION_LIMIT - visibleLength(head + footer) - label.length() - 1;
            if (room > 1) {
                head.append(label).append(escape(shorten(data.memo().strip(), room))).append('\n');
            }
        }
        return head.append(footer).toString();
    }

    private static String proofTime(Instant instant) {
        if (instant == null) return "нет данных";
        return PROOF_TIME.format(instant.atOffset(ZoneOffset.UTC)) + " UTC / "
                + PROOF_TIME.format(instant.atZone(MOSCOW)) + " МСК";
    }

    private static int visibleLength(String html) {
        return html.replaceAll("<[^>]+>", "").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&amp;", "&").length();
    }

    private static String shorten(String text, int limit) {
        if (text == null || text.length() <= limit) {
            return text;
        }
        int end = limit - 1;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end).stripTrailing() + "…";
    }

    private static String link(String url, String title) {
        return "<a href=\"" + escape(url).replace("\"", "&quot;") + "\">" + title + "</a>";
    }

    static String verdict(ApplicationStatus decision, String reason, Integer percent) {
        if (percent != null) {
            return "✅ <b>Принято со снижением на " + percent + "%</b>\nПричина: " + escape(shorten(reason, 240));
        }
        if (decision == ApplicationStatus.APPROVED) {
            return "✅ <b>Принято</b>";
        }
        return "❌ <b>Отклонено</b>" + (reason != null ? ": " + escape(shorten(reason, 240)) : "");
    }

    static Map<String, Object> decisionKeyboard(long assignmentId) {
        return keyboard(List.of(List.of(
                button("✅ Принять", "ok:" + assignmentId),
                button("❌ Отклонить", "no:" + assignmentId)),
                List.of(button("↘️ Снизить выплату", "cut:" + assignmentId)),
                List.of(skipButton(assignmentId))));
    }

    private static Map<String, Object> skipButton(long assignmentId) {
        return button("⏭ Пропустить", "skip:" + assignmentId);
    }

    static Map<String, Object> reductionKeyboard(ModerationQueue.Reduction draft) {
        String key = draft.assignmentId() + ":" + draft.replyId();
        return keyboard(List.of(List.of(
                button("✅ Одобрить −" + draft.percent() + "%", "apply:" + key),
                button("Отмена", "cancel:" + key)),
                List.of(button("⏭ Пропустить", "skipcut:" + key))));
    }

    static Map<String, Object> reasonsKeyboard(long assignmentId) {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (int i = 0; i < REASONS.size(); i++) {
            rows.add(List.of(button(REASONS.get(i), "rj:" + assignmentId + ":" + i)));
        }
        rows.add(List.of(button("✍️ Своя причина", "rt:" + assignmentId)));
        rows.add(List.of(button("↩️ Назад", "bk:" + assignmentId), skipButton(assignmentId)));
        return keyboard(rows);
    }
}
