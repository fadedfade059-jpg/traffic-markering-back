package ru.trafficmarkering.service.moderation;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Скачивание ролика для бота модерации. Вместо yt-dlp — шелл-скрипт-заглушка, вместо площадки —
 * локальный HTTP-сервер на 127.0.0.1: в сеть тест не ходит.
 */
class ModerationVideoFetcherTest {

    private static final String VIDEO = "https://www.tiktok.com/@anya/video/1";

    @TempDir
    Path temp;

    private final ModerationProperties properties = new ModerationProperties();
    private final ScrapeCreatorsApi scrape = mock(ScrapeCreatorsApi.class);
    private ModerationVideoFetcher fetcher;
    private Path workDir;
    private HttpServer server;
    private final Map<String, String> referers = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        workDir = temp.resolve("work");
        properties.setWorkDir(workDir.toString());
        properties.setYtDlp("");
        fetcher = new ModerationVideoFetcher(properties, scrape);
    }

    @AfterEach
    void tearDown() {
        fetcher.stop();
        if (server != null) {
            server.stop(0);
        }
    }

    /** Заглушка yt-dlp: тело скрипта получает $dir — папку из аргумента -o */
    private void fakeYtDlp(String body) throws IOException {
        Path script = temp.resolve("yt-dlp");
        Files.writeString(script, """
                #!/bin/sh
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; fi
                  shift
                done
                dir=$(dirname "$out")
                """ + body + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        properties.setYtDlp(script.toString());
    }

    /** Локальная «площадка»: /ok отдаёт ролик, /empty — пустой ответ, /gone — 404 */
    private String serve(byte[] video) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            referers.put(path, String.valueOf(exchange.getRequestHeaders().getFirst("Referer")));
            byte[] body = switch (path) {
                case "/ok", "/chunked" -> video;
                case "/empty" -> new byte[0];
                default -> null;
            };
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, path.equals("/chunked") ? 0 : body.length == 0 ? -1 : body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
            exchange.close();
        });
        server.start();
        when(scrape.isConfigured()).thenReturn(true);
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private long leftovers() throws IOException {
        if (!Files.exists(workDir)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(workDir)) {
            return files.count();
        }
    }

    @Test
    void preparingNeverCallsProviderEvenWhenTheDownloaderIsUnavailable() throws IOException {
        properties.setYtDlp(temp.resolve("missing-downloader").toString());
        var key = new ModerationVideoFetcher.Candidate("DEMO", "https://www.tiktok.com/@demo/video/1000001");
        fetcher.prepareNext(() -> Optional.of(key));
        await().untilAsserted(() -> assertThat(fetcher.prepared(key)).contains(Optional.empty()));
        org.mockito.Mockito.verifyNoInteractions(scrape);
        assertThat(leftovers()).isZero();
        assertThat(fetcher.prepared(key)).isEmpty();
        when(scrape.isConfigured()).thenReturn(true);
        when(scrape.videoFileUrl(Platform.TIKTOK, key.videoUrl())).thenReturn(Optional.empty());
        assertThat(fetcher.afterPreparationFailed(key)).isEmpty();
        verify(scrape).videoFileUrl(Platform.TIKTOK, key.videoUrl());
        assertThat(leftovers()).isZero();
    }

    // ───────── yt-dlp ─────────

    @Test
    void onlyAcceptsCompletedVideoAfterSuccessfulExit() throws IOException {
        for (String name : List.of("video.f137.mp4", "video.f140.m4a", "video.mp4.part", "video.mp4.part-Frag1",
                "video.temp.mp4", "video.m4a", "video.ytdl", "video.jpg")) {
            Files.writeString(temp.resolve(name), "part");
        }
        assertThat(ModerationVideoFetcher.completedVideo(temp, 100, 0)).isEmpty();
        Path finalFile = Files.writeString(temp.resolve("video.mp4"), "ready");
        assertThat(ModerationVideoFetcher.completedVideo(temp, 100, 1)).isEmpty();
        assertThat(ModerationVideoFetcher.completedVideo(temp, 4, 0)).isEmpty();
        assertThat(ModerationVideoFetcher.completedVideo(temp, 5, 0)).contains(finalFile);
    }

    @Test
    @DisplayName("yt-dlp скачал ролик — отдаём файл, cleanup убирает временную папку")
    void ytDlpDownloads() throws IOException {
        fakeYtDlp("printf 'fake-mp4' > \"$dir/video.mp4\"");

        Path file = fetcher.fetch(Platform.TIKTOK, VIDEO).orElseThrow();

        assertThat(file.getFileName().toString()).isEqualTo("video.mp4");
        assertThat(Files.readString(file)).isEqualTo("fake-mp4");
        verify(scrape, never()).videoFileUrl(any(), anyString());
        fetcher.cleanup(file);
        assertThat(file.getParent()).doesNotExist();
        assertThat(leftovers()).isZero();
    }

    @Test
    @DisplayName("yt-dlp не справился (недокачанный .part, ошибка) — папка удаляется, ролика нет")
    void ytDlpFailsCleansUp() throws IOException {
        fakeYtDlp("printf 'x' > \"$dir/video.mp4.part\"; echo 'ERROR: Unsupported URL'; exit 1");

        assertThat(fetcher.fetch(null, VIDEO)).isEmpty();
        assertThat(leftovers()).isZero();
    }

    @Test
    @DisplayName("Ролик больше лимита отправки Telegram — не берём")
    void ytDlpFileOverLimit() throws IOException {
        properties.getTelegram().setOutgoingMaxBytes(4);
        fakeYtDlp("printf '0123456789' > \"$dir/video.mp4\"");

        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();
    }

    @Test
    @DisplayName("yt-dlp не уложился в таймаут — процесс прибит, ролика нет")
    void ytDlpTimeout() throws IOException {
        properties.setDownloadTimeoutSeconds(0);
        fakeYtDlp("exec sleep 30");

        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();
        assertThat(leftovers()).isZero();
    }

    @Test
    @DisplayName("yt-dlp нет в системе — больше его не запускаем, остаётся ScrapeCreators")
    void missingYtDlpDisabledForGood() throws IOException {
        properties.setYtDlp(temp.resolve("no-such-binary").toString());
        String base = serve("direct-video".getBytes(StandardCharsets.UTF_8));
        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenReturn(Optional.of(base + "/ok"));

        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isPresent();
        // даже если бинарник появился, второй раз yt-dlp не пробуем
        fakeYtDlp("printf 'fake-mp4' > \"$dir/video.mp4\"");
        Path second = fetcher.fetch(Platform.TIKTOK, VIDEO).orElseThrow();
        assertThat(second.getFileName().toString()).isEqualTo("direct.mp4");
    }

    // ───────── прямая ссылка от ScrapeCreators ─────────

    @Test
    void cancelledDuringFreeAttemptNeverCallsPaidFallback() throws IOException {
        properties.setYtDlp(temp.resolve("missing-downloader").toString());
        AtomicBoolean expired = new AtomicBoolean();
        when(scrape.isConfigured()).thenAnswer(call -> {
            expired.set(true);
            return true;
        });

        assertThat(fetcher.fetchCurrentTikTok(VIDEO, expired::get)).isEmpty();
        assertThat(expired).isTrue();
        verify(scrape, never()).videoFileUrl(any(), anyString());
        assertThat(leftovers()).isZero();
    }

    @Test
    void unavailableClaimCheckCleansUpWithoutPaidRequest() throws IOException {
        when(scrape.isConfigured()).thenReturn(true);
        assertThatThrownBy(() -> fetcher.fetchCurrentTikTok(VIDEO, () -> {
            throw new IllegalStateException("unknown");
        })).isInstanceOf(IllegalStateException.class);
        verify(scrape, never()).videoFileUrl(any(), anyString());
        assertThat(leftovers()).isZero();
    }

    @Test
    void currentTikTokUsesOnePaidFallbackAndChecksChunkedSize() throws IOException {
        String base = serve("video".getBytes(StandardCharsets.UTF_8));
        properties.getTelegram().setOutgoingMaxBytes(5);
        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenReturn(Optional.of(base + "/chunked"));
        Path result = fetcher.fetchCurrentTikTok(VIDEO, () -> false).orElseThrow();
        assertThat(Files.readString(result)).isEqualTo("video");
        fetcher.cleanup(result);
        verify(scrape).videoFileUrl(Platform.TIKTOK, VIDEO);

        properties.getTelegram().setOutgoingMaxBytes(4);
        assertThat(fetcher.download(base + "/chunked", "stats.mp4")).isEmpty();
        assertThat(leftovers()).isZero();
    }

    @Test
    @DisplayName("Прямая ссылка: файл скачан, Referer площадки передан")
    void directDownload() throws IOException {
        String base = serve("direct-video".getBytes(StandardCharsets.UTF_8));
        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenReturn(Optional.of(base + "/ok"));

        Path file = fetcher.fetch(Platform.TIKTOK, VIDEO).orElseThrow();

        assertThat(Files.readString(file)).isEqualTo("direct-video");
        assertThat(referers.get("/ok")).isEqualTo("https://www.tiktok.com/");

        when(scrape.videoFileUrl(Platform.INSTAGRAM, VIDEO)).thenReturn(Optional.of(base + "/ok"));
        fetcher.fetch(Platform.INSTAGRAM, VIDEO).orElseThrow();
        assertThat(referers.get("/ok")).isEqualTo("https://www.instagram.com/");
    }

    @Test
    @DisplayName("Прямая ссылка: 404, пустой файл, файл больше лимита — ролика нет, мусора нет")
    void directDownloadFailures() throws IOException {
        properties.getTelegram().setOutgoingMaxBytes(5);
        String base = serve("0123456789".getBytes(StandardCharsets.UTF_8));

        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenReturn(Optional.of(base + "/gone"));
        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();
        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenReturn(Optional.of(base + "/empty"));
        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();
        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenReturn(Optional.of(base + "/ok"));
        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();

        assertThat(leftovers()).isZero();
    }

    // ───────── запись статистики из хранилища ─────────

    @Test
    void rejectsOversizeHeadersWithoutWaitingForBody() throws Exception {
        properties.getTelegram().setOutgoingMaxBytes(5);
        assertStoppedBeforeEndOfBody(6);
    }

    @Test
    void idleBodyAfterFirstChunkIsClosedAndPartialFileRemoved() throws Exception {
        properties.setDownloadTimeoutSeconds(1);
        assertStoppedBeforeEndOfBody(0);
    }

    private void assertStoppedBeforeEndOfBody(long length) throws Exception {
        CountDownLatch sent = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, length);
                if (length == 0) {
                    exchange.getResponseBody().write(1);
                    exchange.getResponseBody().flush();
                }
                sent.countDown();
                release.await(12, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = pool.submit(() -> fetcher.download(url, "stats.mp4"));
            try {
                assertThat(sent.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(result.get(5, TimeUnit.SECONDS)).isEmpty();
                assertThat(leftovers()).isZero();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    @DisplayName("Запись статистики: файл скачан под заданным именем; 404, пустой, больше лимита — нет и мусора нет")
    void statsRecordingDownload() throws IOException {
        String base = serve("stats-video".getBytes(StandardCharsets.UTF_8));

        Path file = fetcher.download(base + "/ok", "A1-stats.mp4").orElseThrow();
        assertThat(Files.readString(file)).isEqualTo("stats-video");
        assertThat(file.getFileName().toString()).isEqualTo("A1-stats.mp4");
        fetcher.cleanup(file);

        assertThat(fetcher.download(base + "/gone", "A1-stats.mp4")).isEmpty();
        assertThat(fetcher.download(base + "/empty", "A1-stats.mp4")).isEmpty();
        assertThat(fetcher.download(null, "A1-stats.mp4")).isEmpty();
        properties.getTelegram().setOutgoingMaxBytes(5);
        assertThat(fetcher.download(base + "/ok", "A1-stats.mp4")).isEmpty();
        assertThat(leftovers()).isZero();
    }

    @Test
    @DisplayName("ScrapeCreators не дал ссылку, упал или вернул мусор — ролика нет")
    void scrapeCreatorsFailures() throws IOException {
        when(scrape.isConfigured()).thenReturn(true);
        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenReturn(Optional.empty());
        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();

        when(scrape.videoFileUrl(Platform.TIKTOK, VIDEO)).thenThrow(new IllegalStateException("квота"));
        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();

        when(scrape.videoFileUrl(Platform.INSTAGRAM, VIDEO)).thenReturn(Optional.of("not a url"));
        assertThat(fetcher.fetch(Platform.INSTAGRAM, VIDEO)).isEmpty();

        assertThat(leftovers()).isZero();
    }

    @Test
    @DisplayName("Без площадки или без ключа ScrapeCreators прямую ссылку не спрашиваем")
    void directSkipped() {
        assertThat(fetcher.fetch(null, VIDEO)).isEmpty();
        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();
        verify(scrape, never()).videoFileUrl(any(), anyString());
    }

    // ───────── граничные случаи ─────────

    @Test
    @DisplayName("Нет ссылки на ролик — ничего не делаем")
    void noVideoUrl() {
        assertThat(fetcher.fetch(Platform.TIKTOK, null)).isEmpty();
        assertThat(fetcher.fetch(Platform.TIKTOK, " ")).isEmpty();
        assertThat(workDir).doesNotExist();
    }

    @Test
    @DisplayName("Рабочую папку не создать — ролика нет, без исключения")
    void workDirUnavailable() throws IOException {
        Path file = Files.writeString(temp.resolve("plain-file"), "x");
        properties.setWorkDir(file.resolve("work").toString());

        assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();
    }

    @Test
    @DisplayName("cleanup терпит null и уже удалённую папку")
    void cleanupTolerant() {
        fetcher.cleanup(null);
        fetcher.cleanup(temp.resolve("missing").resolve("gone"));
        assertThat(temp).exists();
    }
}
