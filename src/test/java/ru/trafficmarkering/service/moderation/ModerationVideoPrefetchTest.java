package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ru.trafficmarkering.service.moderation.ModerationVideoFetcher.Candidate;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Никаких внешних загрузок. Порядок задают барьеры, срок хранения проверяем с управляемыми часами. */
@Timeout(20)
class ModerationVideoPrefetchTest {

    private static final Candidate FIRST = new Candidate("DEMO1", "https://www.tiktok.com/@demo/video/000001");
    private static final Candidate OTHER = new Candidate("DEMO2", "https://www.tiktok.com/@demo/video/000002");
    private static final Path FILE = Path.of("prepared.mp4");
    private final TestClock clock = new TestClock();
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private final ConcurrentLinkedQueue<Candidate> downloads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Path> cleaned = new ConcurrentLinkedQueue<>();
    private ModerationVideoPrefetch prefetch;

    private static final class TestClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T10:00:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private void waitForRelease() {
        try {
            if (!finish.await(10, TimeUnit.SECONDS)) throw new AssertionError("Ожидание не завершилось");
        } catch (InterruptedException stopped) {
            // При остановке работы источник или загрузчик всё ещё могут вернуть подготовленный результат.
            Thread.currentThread().interrupt();
        }
    }

    private void start(Optional<Path> result) throws InterruptedException {
        prefetch = new ModerationVideoPrefetch(candidate -> {
            downloads.add(candidate);
            started.countDown();
            waitForRelease();
            return result;
        }, cleaned::add, clock);
        prefetch.prepare(() -> Optional.of(FIRST));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @AfterEach
    void stop() {
        finish.countDown();
        if (prefetch != null) prefetch.close();
    }

    @Test
    void onlyAnExactMatchTakesThePathOnceAndOwnsCleanup() throws Exception {
        start(Optional.of(FILE));
        finish.countDown();
        var lookups = new AtomicInteger();
        prefetch.prepare(() -> {
            lookups.incrementAndGet();
            return Optional.of(OTHER);
        });
        assertThat(prefetch.take(new Candidate(OTHER.publicId(), FIRST.videoUrl()))).isEmpty();
        assertThat(prefetch.take(new Candidate(FIRST.publicId(), OTHER.videoUrl()))).isEmpty();
        assertThat(prefetch.take(new Candidate(FIRST.publicId(), FIRST.videoUrl()))).contains(Optional.of(FILE));
        assertThat(prefetch.take(FIRST)).isEmpty();
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        prefetch.expire();
        prefetch.close();
        assertThat(lookups).hasValue(0);
        assertThat(downloads).containsExactly(FIRST);
        assertThat(cleaned).isEmpty();
    }

    @Test
    void concurrentTakersShareNoFileAndDoNotHoldTheSlotLockDuringDownload() throws Exception {
        start(Optional.of(FILE));
        var lookups = new AtomicInteger();
        try (var callers = Executors.newFixedThreadPool(2)) {
            try {
                var duplicate = callers.submit(() -> prefetch.prepare(() -> {
                    lookups.incrementAndGet();
                    return Optional.of(OTHER);
                }));
                duplicate.get(5, TimeUnit.SECONDS);
                assertThat(callers.submit(() -> prefetch.take(OTHER)).get(5, TimeUnit.SECONDS)).isEmpty();
                var takes = new ExecutorCompletionService<Optional<Optional<Path>>>(callers);
                takes.submit(() -> prefetch.take(FIRST));
                takes.submit(() -> prefetch.take(FIRST));
                // Одна выдача дожидается начатого файла. Вторая сразу видит пустой слот.
                var rejected = takes.poll(5, TimeUnit.SECONDS);
                assertThat(rejected).isNotNull();
                assertThat(rejected.get()).isEmpty();
                finish.countDown();
                var accepted = takes.poll(5, TimeUnit.SECONDS);
                assertThat(accepted).isNotNull();
                assertThat(accepted.get()).contains(Optional.of(FILE));
            } finally {
                finish.countDown();
            }
        }
        assertThat(lookups).hasValue(0);
        assertThat(downloads).containsExactly(FIRST);
        assertThat(cleaned).isEmpty();
    }

    @Test
    void failedLoadIsDistinguishableFromAMissAndConsumedOnce() throws Exception {
        start(Optional.empty());
        finish.countDown();
        assertThat(prefetch.take(OTHER)).isEmpty();
        assertThat(prefetch.take(FIRST)).contains(Optional.empty());
        assertThat(prefetch.take(FIRST)).isEmpty();
        assertThat(downloads).containsExactly(FIRST);
        assertThat(cleaned).isEmpty();
    }

    @Test
    void expirationReclaimsOnlyTheUnconsumedFileAndAllowsAnotherCandidate() throws Exception {
        start(Optional.of(FILE));
        finish.countDown();
        prefetch.expire();
        assertThat(cleaned).isEmpty();
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        prefetch.expire();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(cleaned).containsExactly(FILE));
        prefetch.expire();
        assertThat(prefetch.take(FIRST)).isEmpty();
        // Уборка из обратного вызова может закончиться до выхода фонового задания.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            prefetch.prepare(() -> Optional.of(OTHER));
            assertThat(downloads).containsExactly(FIRST, OTHER);
        });
        assertThat(prefetch.take(OTHER)).contains(Optional.of(FILE));
        assertThat(cleaned).containsExactly(FILE);
    }

    @Test
    void expiredMatchIsNotHandedOutEvenBeforeTheScheduledSweep() throws Exception {
        start(Optional.of(FILE));
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        assertThat(prefetch.take(FIRST)).isEmpty();
        assertThat(prefetch.take(FIRST)).isEmpty();
        finish.countDown();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(cleaned).containsExactly(FILE));
        prefetch.close();
        assertThat(cleaned).containsExactly(FILE);
    }

    @Test
    void slowCleanupDoesNotBlockTheSlot() throws Exception {
        var cleaning = new CountDownLatch(1);
        prefetch = new ModerationVideoPrefetch(candidate -> {
            started.countDown();
            return Optional.of(FILE);
        }, path -> {
            cleaned.add(path);
            cleaning.countDown();
            waitForRelease();
        }, clock);
        prefetch.prepare(() -> Optional.of(FIRST));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        try (var callers = Executors.newFixedThreadPool(2)) {
            try {
                var expiration = callers.submit(prefetch::expire);
                assertThat(cleaning.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(callers.submit(() -> prefetch.take(FIRST)).get(5, TimeUnit.SECONDS)).isEmpty();
                finish.countDown();
                expiration.get(5, TimeUnit.SECONDS);
            } finally {
                finish.countDown();
            }
        }
        assertThat(cleaned).containsExactly(FILE);
    }

    @Test
    void blockedCandidateLookupDoesNotBlockDeliveryOrStartDownloadsAfterShutdown() throws Exception {
        var worker = new CompletableFuture<Thread>();
        prefetch = new ModerationVideoPrefetch(candidate -> {
            downloads.add(candidate);
            return Optional.of(FILE);
        }, cleaned::add, clock);
        prefetch.prepare(() -> {
            worker.complete(Thread.currentThread());
            waitForRelease();
            return Optional.of(FIRST);
        });
        Thread selecting = worker.get(5, TimeUnit.SECONDS);
        assertThat(selecting).isNotSameAs(Thread.currentThread());
        assertThat(prefetch.take(FIRST)).isEmpty();
        prefetch.close();
        finish.countDown();
        assertThat(selecting.join(Duration.ofSeconds(5))).isTrue();
        assertThat(downloads).isEmpty();
        assertThat(cleaned).isEmpty();
    }

    @Test
    void closingDuringDownloadCleansALateResultAndStopsAcceptingWork() throws Exception {
        start(Optional.of(FILE));
        prefetch.close();
        finish.countDown();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(cleaned).containsExactly(FILE));
        assertThat(prefetch.take(FIRST)).isEmpty();
        prefetch.prepare(() -> Optional.of(OTHER));
        prefetch.close();
        assertThat(downloads).containsExactly(FIRST);
        assertThat(cleaned).containsExactly(FILE);
    }
}
