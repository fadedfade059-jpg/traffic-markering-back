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
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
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
        if (server != null) {
            server.stop(0);
        }
    }

    /** Заглушка yt-dlp: тело скрипта получает $dir — папку из аргумента -o */
    private void fakeYtDlp(String body) throws IOException {
        if (java.io.File.separatorChar == '\\') {
            Path script = temp.resolve("yt-dlp.cmd");
            // Mirror the same four fixtures without a POSIX shell or network access.
            String command = switch (body) {
                case "printf 'fake-mp4' > \"$dir/video.mp4\"" -> ">\"%~dp2video.mp4\" <nul set /p \"=fake-mp4\"";
                case "printf '0123456789' > \"$dir/video.mp4\"" -> ">\"%~dp2video.mp4\" <nul set /p \"=0123456789\"";
                case "printf 'x' > \"$dir/video.mp4.part\"; echo 'ERROR: Unsupported URL'; exit 1" ->
                        ">\"%~dp2video.mp4.part\" echo x\r\necho ERROR: Unsupported URL\r\nexit /b 1";
                case "exec sleep 30" -> "for /l %%i in (1,1,100000) do @rem busy";
                default -> throw new IllegalArgumentException("Unknown test fixture");
            };
            Files.writeString(script, """
                    @echo off
                    :scan
                    if "%~1"=="" exit /b 2
                    if "%~1"=="-o" goto output
                    shift
                    goto scan
                    :output
                    """ + command + "\r\nexit /b 0\r\n");
            properties.setYtDlp(script.toString());
            return;
        }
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
                case "/ok" -> video;
                case "/empty" -> new byte[0];
                default -> null;
            };
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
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

    // ───────── yt-dlp ─────────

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

        for (int attempt=0;attempt<5;attempt++) {
            assertThat(fetcher.fetch(Platform.TIKTOK, VIDEO)).isEmpty();
            assertThat(leftovers()).isZero();
        }
    }

    /** Two local JVMs stand in for yt-dlp and ffmpeg. Never invoke a downloader or look up a process by name. */
    public static final class DownloadFixture {
        static List<String> command(String role, Path marker) {
            var executable = Path.of(System.getProperty("java.home"),"bin",
                    java.io.File.separatorChar == '\\' ? "java.exe" : "java");
            var classes = Path.of(java.net.URI.create(DownloadFixture.class.getProtectionDomain()
                    .getCodeSource().getLocation().toExternalForm()));
            return List.of(executable.toString(),"-cp",classes.toString(),DownloadFixture.class.getName(),role,marker.toString());
        }

        public static void main(String[] args) throws Exception {
            Path marker=Path.of(args[1]);
            if ("parent".equals(args[0])) {
                new ProcessBuilder(command("ffmpeg",marker)).inheritIO().start().waitFor();
            } else {
                try (var stream=Files.newOutputStream(marker)) {
                    stream.write(1);
                    stream.flush();
                    Thread.sleep(30_000);
                }
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void timeoutOrInterruptionStopsOnlyTheSpawnedDownloadAndItsEncoder(boolean interrupt) throws Exception {
        properties.setYtDlp("test-only");
        properties.setDownloadTimeoutSeconds(1);
        class FixtureFetcher extends ModerationVideoFetcher {
            Process parent;
            ProcessHandle encoder;

            FixtureFetcher() {
                super(ModerationVideoFetcherTest.this.properties, ModerationVideoFetcherTest.this.scrape);
            }

            @Override Process startDownload(ProcessBuilder builder) throws IOException {
                Path marker = builder.redirectOutput().file().toPath().resolveSibling("ffmpeg.ready");
                parent = builder.command(DownloadFixture.command("parent",marker)).start();
                long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                while (parent.isAlive() && (!Files.exists(marker) || Files.size(marker)==0)
                        && System.nanoTime()<until) {
                    java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
                }
                assertThat(marker).hasSize(1);
                encoder=parent.children().findFirst().orElseThrow();
                assertThat(encoder.isAlive()).isTrue();
                if (interrupt) Thread.currentThread().interrupt();
                return parent;
            }
        }
        var fixture = new FixtureFetcher();
        try {
            var result = fixture.fetch(Platform.TIKTOK,"synthetic-only");
            assertThat(Thread.interrupted()).isEqualTo(interrupt);
            assertThat(result).isEmpty();
            assertThat(fixture.parent.isAlive()).isFalse();
            assertThat(fixture.encoder.isAlive()).isFalse();
            assertThat(leftovers()).isZero();
            verify(scrape,never()).videoFileUrl(any(),anyString());
            if (interrupt) verify(scrape,never()).isConfigured();
        } finally {
            Thread.interrupted();
            if (fixture.encoder != null && fixture.encoder.isAlive()) fixture.encoder.destroyForcibly();
            if (fixture.parent != null && fixture.parent.isAlive()) {
                fixture.parent.descendants().forEach(ProcessHandle::destroyForcibly);
                fixture.parent.destroyForcibly().waitFor(2,java.util.concurrent.TimeUnit.SECONDS);
            }
        }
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
    void cleanupTolerant() throws IOException {
        Files.createDirectories(workDir);
        Path sentinel=Files.writeString(workDir.resolve("other-job.txt"),"other");
        Path finished=Files.createDirectory(workDir.resolve(java.util.UUID.randomUUID().toString()));
        fetcher.cleanup(finished);
        fetcher.cleanup(finished);
        assertThat(finished).doesNotExist();
        assertThat(sentinel).hasContent("other");
        fetcher.cleanup(null);
        fetcher.cleanup(temp.resolve("missing").resolve("gone"));
        assertThat(temp).exists();
    }
}
