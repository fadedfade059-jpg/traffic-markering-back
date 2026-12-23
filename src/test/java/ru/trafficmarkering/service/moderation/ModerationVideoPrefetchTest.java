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
import java.util.List;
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
    private static final Candidate THIRD = new Candidate("DEMO3", "https://www.tiktok.com/@demo/video/000003");
    private static final Path FILE = Path.of("prepared.mp4");
    private static final Path SECOND_FILE = Path.of("second.mp4");
    private final TestClock clock = new TestClock();
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private final ConcurrentLinkedQueue<Candidate> downloads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Path> cleaned = new ConcurrentLinkedQueue<>();
    private ModerationVideoPrefetch prefetch;

    private static final class TestClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T10:00:00Z");
        private volatile CountDownLatch reads = new CountDownLatch(0);

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() {
            Instant value = now;
            reads.countDown();
            return value;
        }

        void awaitReads() throws InterruptedException {
            assertThat(reads.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    /** Переводим часы только после того, как загрузчик зафиксировал время готовности файла. */
    private void completeLoads(int count) throws InterruptedException {
        clock.reads = new CountDownLatch(count);
        finish.countDown();
        clock.awaitReads();
    }

    private void waitForRelease() {
        waitFor(finish);
    }

    private static void waitFor(CountDownLatch gate) {
        try {
            if (!gate.await(10, TimeUnit.SECONDS)) throw new AssertionError("Ожидание не завершилось");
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
    void takeReadyNeverWaitsOrStealsAnUnfinishedSlotAndTransfersOwnershipOnlyOnce() throws Exception {
        start(Optional.of(FILE));
        assertThat(prefetch.takeReady(FIRST)).isEmpty();
        finish.countDown();
        await().untilAsserted(() -> assertThat(prefetch.takeReady(FIRST)).contains(FILE));
        assertThat(prefetch.takeReady(FIRST)).isEmpty();
        assertThat(prefetch.take(FIRST)).isEmpty();
        prefetch.close();
        assertThat(cleaned).isEmpty();
        assertThat(downloads).containsExactly(FIRST);
    }

    @Test
    void takeReadyLeavesExpiredFilesForCleanup() throws Exception {
        start(Optional.of(FILE));
        completeLoads(1);
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        assertThat(prefetch.takeReady(FIRST)).isEmpty();
        prefetch.expire();
        await().untilAsserted(() -> assertThat(cleaned).containsExactly(FILE));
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
        completeLoads(1);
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
        completeLoads(1);
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        assertThat(prefetch.take(FIRST)).isEmpty();
        assertThat(prefetch.take(FIRST)).isEmpty();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(cleaned).containsExactly(FILE));
        prefetch.close();
        assertThat(cleaned).containsExactly(FILE);
    }

    @Test
    void slowCleanupDoesNotBlockTheSlot() throws Exception {
        var cleaning = new CountDownLatch(1);
        prefetch = new ModerationVideoPrefetch(candidate -> {
            clock.reads = new CountDownLatch(1);
            started.countDown();
            return Optional.of(FILE);
        }, path -> {
            cleaned.add(path);
            cleaning.countDown();
            waitForRelease();
        }, clock);
        prefetch.prepare(() -> Optional.of(FIRST));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        clock.awaitReads();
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

    @Test
    void windowLoadsTwoDifferentPublicClipsAndReadyOneDoesNotWaitForSlowOne() throws Exception {
        var both = new CountDownLatch(2);
        prefetch = new ModerationVideoPrefetch(key -> {
            downloads.add(key);
            both.countDown();
            if (key.equals(FIRST)) waitForRelease();
            return Optional.of(key.equals(FIRST) ? FILE : SECOND_FILE);
        }, cleaned::add, clock);
        var unsupported = new Candidate("OTHER", "https://example.test/video/000004");
        prefetch.prepareWindow(() -> List.of(unsupported, FIRST, FIRST, OTHER, THIRD));
        assertThat(both.await(5, TimeUnit.SECONDS)).isTrue();
        try (var caller = Executors.newSingleThreadExecutor()) {
            try {
                assertThat(caller.submit(() -> prefetch.take(OTHER)).get(5, TimeUnit.SECONDS))
                        .contains(Optional.of(SECOND_FILE));
                assertThat(prefetch.take(OTHER)).isEmpty();
                assertThat(prefetch.take(THIRD)).isEmpty();
            } finally {
                finish.countDown();
            }
        }
        assertThat(prefetch.take(FIRST)).contains(Optional.of(FILE));
        assertThat(downloads).containsExactlyInAnyOrder(FIRST, OTHER);
        assertThat(cleaned).isEmpty();
    }

    @Test
    void slowDownloadStillHasTwoMinutesWhenItFinishes() throws Exception {
        start(Optional.of(FILE));
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        prefetch.expire();
        completeLoads(1);
        clock.now = clock.now.plusSeconds(119);
        assertThat(prefetch.take(FIRST)).contains(Optional.of(FILE));
        assertThat(cleaned).isEmpty();
    }

    private void startWindow() throws Exception {
        var both = new CountDownLatch(2);
        prefetch = new ModerationVideoPrefetch(key -> {
            downloads.add(key);
            both.countDown();
            waitForRelease();
            return Optional.of(key.equals(FIRST) ? FILE : key.equals(OTHER) ? SECOND_FILE : Path.of("third.mp4"));
        }, cleaned::add, clock);
        prefetch.prepareWindow(() -> List.of(FIRST, OTHER));
        assertThat(both.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void expiredForeignKeysCannotBlockANewWindowUntilTheSweep() throws Exception {
        startWindow();
        completeLoads(2);
        clock.now = clock.now.plus(Duration.ofMinutes(2));
        prefetch.prepareWindow(() -> List.of(THIRD));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(downloads).containsExactlyInAnyOrder(FIRST, OTHER, THIRD);
            assertThat(cleaned).containsExactlyInAnyOrder(FILE, SECOND_FILE);
        });
        assertThat(prefetch.take(FIRST)).isEmpty();
        assertThat(prefetch.take(OTHER)).isEmpty();
        assertThat(prefetch.take(THIRD)).contains(Optional.of(Path.of("third.mp4")));
        prefetch.expire();
        assertThat(cleaned).hasSize(2);
    }

    @Test
    void twoClaimedDownloadsKeepTheirSlotsUntilCompletion() throws Exception {
        startWindow();
        var extra = new AtomicInteger();
        try (var callers = Executors.newFixedThreadPool(2)) {
            clock.reads = new CountDownLatch(2);
            var one = callers.submit(() -> prefetch.take(FIRST));
            var two = callers.submit(() -> prefetch.take(OTHER));
            try {
                clock.awaitReads();
                assertThat(one.isDone()).isFalse();
                assertThat(two.isDone()).isFalse();
                for (int i = 0; i < 50; i++) {
                    prefetch.prepareWindow(() -> {
                        extra.incrementAndGet();
                        return List.of(THIRD);
                    });
                }
                assertThat(prefetch.take(FIRST)).isEmpty();
                assertThat(prefetch.take(OTHER)).isEmpty();
            } finally {
                finish.countDown();
            }
            assertThat(one.get(5, TimeUnit.SECONDS)).contains(Optional.of(FILE));
            assertThat(two.get(5, TimeUnit.SECONDS)).contains(Optional.of(SECOND_FILE));
        }
        assertThat(extra).hasValue(0);
        assertThat(downloads).containsExactlyInAnyOrder(FIRST, OTHER);
    }

    @Test
    void lateQueryCannotDownloadAClipAlreadyTakenDuringLookup() throws Exception {
        start(Optional.of(FILE));
        completeLoads(1);
        var reading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        prefetch.prepareWindow(() -> {
            reading.countDown();
            waitFor(resume);
            return List.of(FIRST, OTHER);
        });
        try {
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(prefetch.take(FIRST)).contains(Optional.of(FILE));
        } finally {
            resume.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(downloads).containsExactly(FIRST, OTHER));
        assertThat(prefetch.take(FIRST)).isEmpty();
        assertThat(prefetch.take(OTHER)).contains(Optional.of(FILE));
    }

    @Test
    void lookupDoesNotDuplicateAnOrdinaryDownloadStartedOnAMiss() throws Exception {
        var lookups = new AtomicInteger();
        prefetch = new ModerationVideoPrefetch(key -> {
            downloads.add(key);
            return Optional.of(FILE);
        }, cleaned::add, clock);
        prefetch.prepareWindow(() -> {
            lookups.incrementAndGet();
            started.countDown();
            waitForRelease();
            return List.of(FIRST, OTHER);
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(prefetch.take(FIRST)).isEmpty();
        for (int i = 0; i < 50; i++) {
            prefetch.prepareWindow(() -> {
                lookups.incrementAndGet();
                return List.of(THIRD);
            });
        }
        finish.countDown();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(downloads).containsExactly(OTHER));
        assertThat(prefetch.take(FIRST)).isEmpty();
        assertThat(prefetch.take(OTHER)).contains(Optional.of(FILE));
        assertThat(lookups).hasValue(1);
    }

    @Test
    void interruptedWaiterLeavesItsLateFileForCleanupAndDoesNotAffectOtherClip() throws Exception {
        startWindow();
        clock.reads = new CountDownLatch(1);
        var result = new CompletableFuture<Optional<Optional<Path>>>();
        Thread waiter = Thread.ofPlatform().daemon().start(() -> result.complete(prefetch.take(FIRST)));
        try {
            clock.awaitReads();
            waiter.interrupt();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains(Optional.empty());
            assertThat(prefetch.take(FIRST)).isEmpty();
        } finally {
            finish.countDown();
        }
        assertThat(prefetch.take(OTHER)).contains(Optional.of(SECOND_FILE));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(cleaned).containsExactly(FILE));
        prefetch.close();
        assertThat(cleaned).containsExactly(FILE);
    }

    @Test
    void closeReclaimsBothLateFilesAndReleasesAWaitingSender() throws Exception {
        startWindow();
        clock.reads = new CountDownLatch(1);
        try (var caller = Executors.newSingleThreadExecutor()) {
            var waiting = caller.submit(() -> prefetch.take(FIRST));
            try {
                clock.awaitReads();
                prefetch.close();
                assertThat(waiting.get(5, TimeUnit.SECONDS)).contains(Optional.empty());
            } finally {
                finish.countDown();
            }
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(cleaned).containsExactlyInAnyOrder(FILE, SECOND_FILE));
        prefetch.close();
        assertThat(cleaned).hasSize(2);
    }
}
