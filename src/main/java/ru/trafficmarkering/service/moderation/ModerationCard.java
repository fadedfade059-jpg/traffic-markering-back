package ru.trafficmarkering.service.moderation;

import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.moderation.ModerationAssignment;
import ru.trafficmarkering.util.MoneyUtil;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/**
 * Карточка ролика в боте модерации. Подпись к видео в Telegram — не больше 1024 символов,
 * считаем длину видимого текста, сохраняя срок ответа и решение.
 */
final class ModerationCard {

    static final int CAPTION_LIMIT = 1024;
    static final List<String> REVISION_REASONS = List.of(
            "Покажите переход от профиля к ролику и его статистике без склеек.",
            "Покажите число просмотров и дату публикации крупным планом.",
            "Покажите страны и доли зрителей в статистике этого ролика.",
            "Покажите разбивку аудитории ролика по возрасту.",
            "Пришлите читаемую запись экрана целиком. Текущую не удаётся проверить.");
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

    /** Всё, что нужно для подписи, — снимается в транзакции, дальше работаем без JPA */
    record Data(String publicId, String campaignTitle, String memo, String creatorName, String platform,
                String videoUrl, String contentTopic, Long rateKopecks, FraudStatus fraudStatus, int fraudScore,
                String statsRecordingKey, Long views, long payout, boolean conditionalBonuses, History history,
                boolean trial, int revisionCount, String progress) {

        static Data trial(ModerationAssignment assignment, History history) {
            var sample = assignment.getTrial();
            return new Data(assignment.getApplicationPublicId(), sample.campaignTitle(), sample.memo(),
                    "Тестовый креатор", sample.platform().getDescription(), sample.videoUrl(), sample.contentTopic(),
                    sample.rateKopecks(), null, 0, sample.statsRecordingKey(), sample.views(), assignment.trialPayout(),
                    false, history, true, 0, "");
        }

        static Data of(Application application, long payout, History history) {
            return of(application, payout, history, "");
        }

        static Data of(Application application, long payout, History history, String progress) {
            Campaign campaign = application.getCampaign();
            boolean snapshot = application.submittedBySnapshot();
            Long views = application.getViews();
            if (snapshot && application.getBillingSnapshot() != null) {
                views = application.getBillingSnapshot().totalViews();
            } else if (!snapshot && application.getViewsSyncedAt() == null && application.totalViews() == 0) {
                views = null;
            }
            return new Data(application.getPublicId(), campaign.getTitle(), campaign.getModerationMemo(),
                    application.getCreator().getName(),
                    application.getPlatform() != null ? application.getPlatform().getDescription() : null,
                    application.getVideoUrl(), application.getContentTopic(),
                    snapshot ? application.reservedRate() : application.rateFor(campaign),
                    application.fraudStatus(), application.fraudScoreValue(), application.getStatsRecordingKey(),
                    views, payout, snapshot && application.reservedRate() > application.creditableRate(), history, false,
                    application.getRevisionCount(), progress);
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
        return render(data, media, statsUrl, deadline, true, false);
    }

    static String early(Data data, Instant expiresAt, ZoneOffset offset, Media media, String statsUrl) {
        return render(data, media, statsUrl, "\n⏳ Ответьте до " + TIME.format(expiresAt.atOffset(offset))
                + " — потом заявка уйдёт другому менеджеру.", true, true);
    }

    static String closed(Data data, Media media, String verdict) {
        return render(data, media, null, "\n" + verdict, false, false);
    }

    private static String render(Data data, Media media, String statsUrl, String footer, boolean pending, boolean early) {
        StringBuilder head = new StringBuilder();
        if (data.trial()) {
            head.append("🧪 <b>ТЕСТ · Без начислений</b>\n");
        }
        head.append("🎬 <b>Ролик на модерацию</b> · <code>").append(escape(data.publicId())).append("</code>\n");
        if (pending && data.progress() != null && !data.progress().isBlank()) {
            head.append("📋 <b>").append(escape(data.progress())).append("</b>\n");
        }
        if (pending && data.revisionCount() > 0) {
            head.append("🔄 Исправленная статистика · доработка №").append(data.revisionCount()).append('\n');
        }
        head.append("Кампания: <b>").append(escape(shorten(data.campaignTitle(), 80))).append("</b>\n");
        head.append("Креатор: ").append(escape(shorten(data.creatorName(), 48)));
        if (data.platform() != null) {
            head.append(" · ").append(escape(data.platform()));
        }
        head.append('\n');
        if (data.contentTopic() != null || (data.rateKopecks() != null && data.rateKopecks() > 0)) {
            List<String> parts = new ArrayList<>();
            if (data.contentTopic() != null) {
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
        if (data.history() != null) {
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
                head.append(early ? " — можно смотреть сразу. Если видео загрузится, оно появится здесь."
                        : " — видео не удалось загрузить в Telegram");
            }
            head.append('\n');
        }
        if (media == Media.BOTH) {
            head.append("🎬 1 — ролик · 2 — запись экрана\n");
        } else if (media == Media.RECORDING) {
            head.append("📊 Вложение — запись экрана\n");
        } else if (statsUrl != null) {
            head.append("📊 ").append(link(statsUrl, "Открыть запись экрана")).append(" · ссылка на час\n");
        }
        if (pending && data.statsRecordingKey() != null) {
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
        return decisionKeyboard(assignmentId, false);
    }

    static Map<String, Object> decisionKeyboard(long assignmentId, boolean trial) {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        rows.add(List.of(
                button("✅ Принять", "ok:" + assignmentId),
                button("❌ Отклонить", "no:" + assignmentId)));
        if (!trial) {
            rows.add(List.of(button("🔄 На доработку", "rev:" + assignmentId)));
        }
        rows.add(List.of(button("↘️ Снизить выплату", "cut:" + assignmentId)));
        rows.add(List.of(skipButton(assignmentId)));
        return keyboard(rows);
    }

    static Map<String, Object> revisionKeyboard(long id) {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        String[] labels = {"Профиль и переход к ролику", "Просмотры и дата", "Страны зрителей",
                "Возраст зрителей", "Нечитаемая запись"};
        for (int i = 0; i < labels.length; i++) {
            rows.add(List.of(button(labels[i], "rvp:" + id + ":" + i)));
        }
        rows.add(List.of(button("✍️ Своя причина", "rvt:" + id)));
        rows.add(List.of(button("↩️ Назад", "bk:" + id)));
        return keyboard(rows);
    }

    static Map<String, Object> revisionConfirm(long id) {
        return keyboard(List.of(List.of(button("Отправить на доработку", "rvs:" + id)),
                List.of(button("↩️ Другой вариант", "rve:" + id))));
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
