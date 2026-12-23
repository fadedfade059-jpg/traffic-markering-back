package ru.trafficmarkering.service.moderation;

import lombok.extern.slf4j.Slf4j;
import ru.trafficmarkering.service.moderation.ModerationVideoFetcher.Candidate;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Один временный ролик на процесс. Файлом владеет либо слот, либо один получивший его отправитель.
 * Чтение БД, сеть, ожидание файла и уборка всегда вне монитора. Здесь нет назначений и чатов.
 */
@Slf4j
final class ModerationVideoPrefetch implements AutoCloseable {
    private static final Duration TTL = Duration.ofMinutes(2);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("moderation-next-video").factory());
    private final Function<Candidate, Optional<Path>> loader;
    private final Consumer<Path> cleanup;
    private final Clock clock;
    private Slot slot;
    private boolean running;
    private boolean closed;

    private record Slot(Candidate key, Instant expires, CompletableFuture<Optional<Path>> result) {}

    ModerationVideoPrefetch(Function<Candidate, Optional<Path>> loader, Consumer<Path> cleanup, Clock clock) {
        this.loader = loader;
        this.cleanup = cleanup;
        this.clock = clock;
    }

    synchronized void prepare(Supplier<Optional<Candidate>> source) {
        if (closed || running || slot != null) {
            return;
        }
        running = true;
        worker.execute(() -> {
            try {
                source.get().ifPresent(this::load);
            } catch (RuntimeException e) {
                log.warn("Модерация: подготовка пропущена ({})", e.getClass().getSimpleName());
            } finally {
                synchronized (this) {
                    running = false;
                }
            }
        });
    }

    private void load(Candidate key) {
        Slot next = new Slot(key, clock.instant().plus(TTL), new CompletableFuture<>());
        synchronized (this) {
            if (closed) {
                return;
            }
            slot = next;
        }
        Optional<Path> file = Optional.empty();
        try {
            file = loader.apply(key);
        } finally {
            next.result.complete(file);
        }
    }

    /** Внешний empty — другой ролик, внутренний — уже пробовали бесплатную загрузку без успеха. */
    Optional<Optional<Path>> take(Candidate key) {
        Slot own;
        synchronized (this) {
            if (closed || slot == null || !slot.key.equals(key)) {
                return Optional.empty();
            }
            own = slot;
            slot = null;
        }
        if (!clock.instant().isBefore(own.expires)) {
            discard(own);
            return Optional.empty();
        }
        // Если загрузка ещё идёт, присоединяемся к ней. У yt-dlp свой предел времени.
        // При остановке отправитель после возврата уберёт файл, даже если отменён.
        boolean ready = own.result.isDone();
        Optional<Path> file = own.result.join();
        log.info("Модерация: подготовка TikTok, готов при назначении={}, получен файл={}", ready, file.isPresent());
        return Optional.of(file);
    }

    void expire() {
        Slot old;
        synchronized (this) {
            if (slot == null || clock.instant().isBefore(slot.expires)) {
                return;
            }
            old = slot;
            slot = null;
        }
        discard(old);
    }

    private void discard(Slot old) {
        old.result.thenAccept(file -> file.ifPresent(cleanup));
    }

    @Override
    public void close() {
        Slot old;
        synchronized (this) {
            closed = true;
            old = slot;
            slot = null;
        }
        if (old != null) {
            discard(old);
        }
        worker.shutdownNow();
    }
}
