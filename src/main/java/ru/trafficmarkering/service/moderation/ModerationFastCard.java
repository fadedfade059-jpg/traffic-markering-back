package ru.trafficmarkering.service.moderation;

import lombok.extern.slf4j.Slf4j;
import ru.trafficmarkering.service.moderation.ModerationCard.Media;
import ru.trafficmarkering.service.moderation.ModerationDelivery.Sent;
import ru.trafficmarkering.service.moderation.ModerationQueue.Claim;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.service.studio.telegram.TelegramClient.RichVideo;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.Predicate;

/**
 * Одна фоновая загрузка для уже назначенной работы. Быстрый результат забирает обычная
 * отправка. Медленный может только дополнить то же сообщение после сохранения в БД.
 */
@Slf4j
final class ModerationFastCard {
    private final Claim claim;
    private final TelegramClient client;
    private final ModerationVideoFetcher fetcher;
    private final Executor workers;
    private final LongPredicate live;
    private final Duration wait;
    private final long started = System.nanoTime();
    private CompletableFuture<Optional<Path>> loading;
    private volatile Object keyboard;
    private volatile boolean abandoned;

    ModerationFastCard(Claim claim, TelegramClient client, ModerationVideoFetcher fetcher, Executor workers,
                       LongPredicate live, Duration wait) {
        this.claim = claim;
        this.client = client;
        this.fetcher = fetcher;
        this.workers = workers;
        this.live = live;
        this.wait = wait;
        this.keyboard = ModerationCard.decisionKeyboard(claim.assignmentId());
    }

    private boolean cancelled() {
        return abandoned || Thread.currentThread().isInterrupted() || !live.test(0);
    }

    private Optional<Path> download() {
        var key = new ModerationVideoFetcher.Candidate(claim.card().publicId(), claim.videoUrl());
        if (key.eligible()) {
            var prepared = fetcher.prepared(key);
            if (prepared.isPresent()) {
                return prepared.get().or(() -> cancelled() ? Optional.empty() : fetcher.afterPreparationFailed(key));
            }
        }
        return fetcher.fetchCurrentTikTok(claim.videoUrl(), this::cancelled);
    }

    Optional<Path> firstResult() {
        try {
            loading = CompletableFuture.supplyAsync(this::download, workers);
        } catch (RejectedExecutionException full) {
            var key = new ModerationVideoFetcher.Candidate(claim.card().publicId(), claim.videoUrl());
            if (key.eligible()) {
                var ready = fetcher.takeReady(key);
                if (ready.isPresent()) {
                    return ready;
                }
            }
            // Отправляем доступные доказательства и ссылку вместо ожидания занятого пула.
            log.info("Модерация: все загрузчики TikTok заняты, используем ссылку");
            return Optional.empty();
        }
        try {
            loading.get(wait.toMillis(), TimeUnit.MILLISECONDS);
            return consume();
        } catch (TimeoutException slow) {
            return Optional.empty();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException failed) {
            return consume();
        }
    }

    boolean pending() {
        return loading != null;
    }

    boolean ready() {
        return loading.isDone();
    }

    Optional<Path> consume() {
        var task = loading;
        loading = null;
        return task.join();
    }

    void menu(long chat, Object buttons) {
        if (chat == claim.chatId()) {
            keyboard = buttons;
        }
    }

    /** Вызывается ровно раз в finally после первой отправки, в том числе при её отмене.
     * Не отменяем future с владельцем файла, иначе пропадёт результат для уборки. */
    void finish(Sent saved, Executor uploads, Predicate<Sent> store, Consumer<Sent> reconcile, Runnable release) {
        if (loading == null) {
            release.run();
            return;
        }
        abandoned = saved == null;
        loading.whenComplete((file, failure) -> {
            if (failure != null) {
                log.warn("Модерация: фоновая загрузка TikTok завершилась ошибкой");
            } else if (saved != null && file.isPresent() && !Thread.currentThread().isInterrupted()) {
                try {
                    // При уже готовом файле whenComplete выполняется в потоке отправителя.
                    // Ни его, ни загрузчиков TikTok не задерживаем сетевой правкой в Telegram.
                    uploads.execute(() -> {
                        try {
                            attach(saved, file.get(), store, reconcile);
                        } catch (RuntimeException error) {
                            log.warn("Модерация: не удалось дополнить карточку ({})", error.getClass().getSimpleName());
                        } finally {
                            cleanup(file, release);
                        }
                    });
                    return;
                } catch (RejectedExecutionException busy) {
                    log.info("Модерация: очередь догрузки занята, оставляем исходную карточку");
                }
            }
            cleanup(file, release);
        });
    }

    private void cleanup(Optional<Path> file, Runnable release) {
        try {
            release.run();
        } finally {
            if (file != null) file.ifPresent(fetcher::cleanup);
        }
    }

    private void attach(Sent saved, Path video, Predicate<Sent> store, Consumer<Sent> reconcile) {
        long message = saved.messageId();
        long chat = claim.chatId();
        if (saved.media().hasRecording() && saved.recordingId() == null) {
            return; // Не убираем запись, если Telegram не вернул её идентификатор.
        }
        if (!live.test(message)) {
            return;
        }
        RichVideo stats = saved.recordingId() == null ? null : new RichVideo(saved.recordingId(), null);
        Media media = stats == null ? Media.VIDEO : Media.BOTH;
        String html = ModerationCard.text(claim.card(), saved.deadline(), claim.offset(), media, claim.statsUrl());
        Object original = keyboard;
        Sent upgraded = null;
        try {
            var result = client.updateReview(chat, message, new RichVideo(null, video), stats, html, original);
            upgraded = new Sent(message, media, result.videoFileId(), result.statsFileId(), saved.deadline());
            if (!store.test(upgraded)) {
                return;
            }
            log.info("Модерация: ролик добавлен в ту же карточку, мс={}",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } finally {
            // Решение или переход в меню могли произойти во время загрузки в Telegram.
            // Не закрываем транзакцию сетевым ожиданием. Повторно сообщение не отправляем.
            if (!live.test(message)) {
                if (upgraded != null) {
                    reconcile.accept(upgraded);
                } else {
                    // Не повторяем неоднозначную правку и не удаляем уже показанный итог.
                    client.editMarkup(chat, message, null);
                }
            } else if (keyboard != original) {
                client.editMarkup(chat, message, keyboard);
            }
        }
    }
}
