package ru.trafficmarkering.service.moderation;

import lombok.extern.slf4j.Slf4j;
import ru.trafficmarkering.service.moderation.ModerationVideoFetcher.Candidate;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * До двух временных роликов на процесс, без назначений и чатов. У файла один владелец:
 * слот до передачи или забравший его отправитель. Сеть, БД, ожидание и уборка вне монитора.
 */
@Slf4j
final class ModerationVideoPrefetch implements AutoCloseable {
    private static final int CAPACITY = 2;
    private static final Duration TTL = Duration.ofMinutes(2);
    private final ThreadPoolExecutor selector = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), Thread.ofPlatform().daemon().name("moderation-next-lookup").factory());
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(CAPACITY, CAPACITY, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(CAPACITY), Thread.ofPlatform().daemon().name("moderation-next-video-", 1).factory());
    private final Function<Candidate, Optional<Path>> loader;
    private final Consumer<Path> cleanup;
    private final Clock clock;
    private final Map<Candidate, Slot> slots = new HashMap<>();
    private boolean selecting;
    private boolean closed;

    // Пока шёл SELECT, отправитель мог забрать файл или начать обычную загрузку после промаха.
    // При слишком долгом чтении проще отбросить весь устаревший результат, чем копить ключи.
    private static final int MAX_TAKES_DURING_LOOKUP = 16;
    private final Set<Candidate> takenDuringLookup = new HashSet<>();

    private static final class Slot {
        final CompletableFuture<Optional<Path>> result = new CompletableFuture<>();
        Instant expires;
        boolean taken;

        boolean expired(Instant now) {
            return expires != null && !now.isBefore(expires);
        }
    }

    ModerationVideoPrefetch(Function<Candidate, Optional<Path>> loader, Consumer<Path> cleanup, Clock clock) {
        this.loader = loader;
        this.cleanup = cleanup;
        this.clock = clock;
    }

    void prepare(Supplier<Optional<Candidate>> source) {
        request(() -> source.get().stream().toList(), 1);
    }

    void prepareWindow(Supplier<List<Candidate>> source) {
        request(source, CAPACITY);
    }

    /** Один сигнал — не более одного запроса. Пока он идёт, новые сигналы не накапливаем. */
    private synchronized void request(Supplier<List<Candidate>> source, int limit) {
        if (closed || selecting) {
            return;
        }
        Instant now = clock.instant();
        if (slots.values().stream().filter(slot -> !slot.expired(now)).count() >= limit) {
            return;
        }
        selecting = true;
        slots.forEach((key, slot) -> {
            if (slot.taken) {
                takenDuringLookup.add(key);
            }
        });
        try {
            selector.execute(() -> select(source, limit));
        } catch (RejectedExecutionException busy) {
            selecting = false;
            takenDuringLookup.clear();
        }
    }

    private void select(Supplier<List<Candidate>> source, int limit) {
        List<Slot> expired = new ArrayList<>(CAPACITY);
        List<Candidate> keys = List.of();
        try {
            keys = source.get().stream().filter(Candidate::eligible).distinct().limit(limit).toList();
        } catch (RuntimeException e) {
            log.warn("Модерация: подготовка пропущена ({})", e.getClass().getSimpleName());
        }
        synchronized (this) {
            selecting = false;
            if (!closed && takenDuringLookup.size() < MAX_TAKES_DURING_LOOKUP) {
                removeExpired(expired);
                for (Candidate key : keys) {
                    if (slots.size() >= limit) {
                        break;
                    }
                    if (!takenDuringLookup.contains(key) && !slots.containsKey(key)) {
                        reserve(key);
                    }
                }
            }
            takenDuringLookup.clear();
        }
        expired.forEach(this::discard);
    }

    private void reserve(Candidate key) {
        Slot slot = new Slot();
        slots.put(key, slot);
        try {
            workers.execute(() -> load(key, slot));
        } catch (RejectedExecutionException busy) {
            slots.remove(key, slot);
        }
    }

    private void load(Candidate key, Slot slot) {
        synchronized (this) {
            if (closed) {
                return;
            }
        }
        Optional<Path> file = Optional.empty();
        try {
            file = loader.apply(key);
        } catch (RuntimeException e) {
            log.warn("Модерация: ролик не подготовлен ({})", e.getClass().getSimpleName());
        } finally {
            boolean stopped;
            synchronized (this) {
                stopped = closed;
                if (slot.taken) {
                    slots.remove(key, slot);
                } else {
                    slot.expires = clock.instant().plus(TTL);
                }
            }
            if (stopped || !slot.result.complete(file)) {
                clean(file);
            }
        }
    }

    private void noteTake(Candidate key) {
        if (selecting && takenDuringLookup.size() < MAX_TAKES_DURING_LOOKUP) {
            takenDuringLookup.add(key);
        }
    }

    /** При занятом пуле забираем только готовый файл. Незавершённый слот не трогаем. */
    synchronized Optional<Path> takeReady(Candidate key) {
        Slot slot = slots.get(key);
        if (closed || slot == null || slot.taken || slot.expired(clock.instant())) {
            return Optional.empty();
        }
        Optional<Path> file = slot.result.getNow(Optional.empty());
        if (file.isPresent()) {
            noteTake(key);
            slot.taken = true;
            slots.remove(key);
        }
        return file;
    }

    /** Внешний empty — другой ролик, внутренний — уже пробовали бесплатную загрузку без успеха. */
    Optional<Optional<Path>> take(Candidate key) {
        Slot own;
        boolean expired;
        synchronized (this) {
            if (closed) {
                return Optional.empty();
            }
            noteTake(key);
            own = slots.get(key);
            if (own == null || own.taken) {
                return Optional.empty();
            }
            expired = own.expired(clock.instant());
            own.taken = true;
            // Забранная загрузка до её завершения продолжает занимать место в лимите.
            if (own.expires != null) {
                slots.remove(key);
            }
        }
        if (expired) {
            discard(own);
            return Optional.empty();
        }
        boolean ready = own.result.isDone();
        try {
            Optional<Path> file = own.result.get();
            log.info("Модерация: подготовка TikTok, готов при назначении={}, получен файл={}", ready, file.isPresent());
            return Optional.of(file);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            discard(own);
            return Optional.of(Optional.empty());
        } catch (ExecutionException failed) {
            return Optional.of(Optional.empty());
        }
    }

    void expire() {
        List<Slot> expired = new ArrayList<>(CAPACITY);
        synchronized (this) {
            removeExpired(expired);
        }
        expired.forEach(this::discard);
    }

    private void removeExpired(List<Slot> expired) {
        Instant now = clock.instant();
        var iterator = slots.values().iterator();
        while (iterator.hasNext()) {
            Slot slot = iterator.next();
            if (slot.expired(now)) {
                iterator.remove();
                expired.add(slot);
            }
        }
    }

    private void discard(Slot old) {
        old.result.thenAccept(this::clean);
    }

    private void clean(Optional<Path> file) {
        try {
            file.ifPresent(cleanup);
        } catch (RuntimeException e) {
            log.warn("Модерация: не удалось удалить временный ролик ({})", e.getClass().getSimpleName());
        }
    }

    @Override
    public void close() {
        List<Slot> pending;
        synchronized (this) {
            closed = true;
            pending = List.copyOf(slots.values());
            slots.clear();
        }
        selector.shutdownNow();
        workers.shutdownNow();
        for (Slot slot : pending) {
            // Отменяем и ещё не начатые задачи. Поздний результат удалит сам загрузчик.
            if (!slot.result.complete(Optional.empty()) && !slot.taken) {
                discard(slot);
            }
        }
    }
}
