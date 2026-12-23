package ru.trafficmarkering.service.moderation;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Скачивает ролик с площадки, чтобы менеджер смотрел его прямо в Telegram.
 * Сначала yt-dlp, затем прямая ссылка от ScrapeCreators; не вышло — менеджер получит ссылку.
 */
@Slf4j
@Component
public class ModerationVideoFetcher {

    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0 Safari/537.36";

    private final ModerationProperties properties;
    private final ScrapeCreatorsApi scrape;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private volatile boolean ytDlpMissing;
    private final ModerationVideoPrefetch next = new ModerationVideoPrefetch(this::freeVideo, this::cleanup, Clock.systemUTC());

    record Candidate(String publicId, String videoUrl) {
        boolean eligible() {
            return publicId != null && !publicId.isBlank() && videoUrl != null && videoUrl.length() <= 1024
                    && videoUrl.matches("https://(?:(?:www|m)[.])?tiktok[.]com/(?:@[A-Za-z0-9_.]+/|share/)?video/[0-9]{6,32}/?(?:[?][^# ]*)?");
        }
    }

    void prepareNext(Supplier<Optional<Candidate>> source) {
        if (!ytDlpMissing && properties.getYtDlp() != null && !properties.getYtDlp().isBlank()) {
            next.prepare(() -> source.get().filter(Candidate::eligible));
        }
    }

    void prepareWindow(Supplier<List<Candidate>> source) {
        if (!ytDlpMissing && properties.getYtDlp() != null && !properties.getYtDlp().isBlank()) {
            next.prepareWindow(() -> source.get().stream().limit(2).filter(Candidate::eligible).toList());
        }
    }

    @Scheduled(fixedDelay = 15000)
    void expireNext() {
        next.expire();
    }

    @PreDestroy
    void stop() {
        next.close();
    }

    private Optional<Path> freeVideo(Candidate key) {
        // Разрешён только прямой публичный TikTok. Убираем параметры пересылки.
        String url = key.videoUrl().split("[?]", 2)[0];
        Path dir = workDir();
        if (dir == null) {
            return Optional.empty();
        }
        Optional<Path> file = Optional.empty();
        try {
            file = ytDlp(url, dir, properties.uploadLimit());
            return file;
        } finally {
            if (file.isEmpty()) {
                cleanup(dir);
            }
        }
    }

    /** Только после обычного назначения. Повторно yt-dlp для уже обработанной ссылки не запускаем. */
    Optional<Optional<Path>> prepared(Candidate key) {
        return next.take(key);
    }

    Optional<Path> takeReady(Candidate key) {
        return next.takeReady(key);
    }

    Optional<Path> afterPreparationFailed(Candidate key) {
        return fetch(Platform.TIKTOK, key.videoUrl(), true, () -> false);
    }

    public ModerationVideoFetcher(ModerationProperties properties, ScrapeCreatorsApi scrape) {
        this.properties = properties;
        this.scrape = scrape;
    }

    /** Временная папка с роликом; вызывающий удаляет её через {@link #cleanup(Path)} */
    public Optional<Path> fetch(Platform platform, String videoUrl) {
        return fetch(platform, videoUrl, false, () -> false);
    }

    /** Для назначенного TikTok проверяем актуальность ещё раз после долгой попытки yt-dlp. */
    Optional<Path> fetchCurrentTikTok(String videoUrl, BooleanSupplier cancelled) {
        return fetch(Platform.TIKTOK, videoUrl, false, cancelled);
    }

    private Optional<Path> fetch(Platform platform, String videoUrl, boolean alreadyTried, BooleanSupplier cancelled) {
        if (videoUrl == null || videoUrl.isBlank()) {
            return Optional.empty();
        }
        Path dir = workDir();
        if (dir == null) {
            return Optional.empty();
        }
        Optional<Path> file = Optional.empty();
        try {
            long limit = properties.uploadLimit();
            if (!alreadyTried) {
                file = ytDlp(videoUrl, dir, limit);
            }
            if (file.isEmpty() && platform != null && !Thread.currentThread().isInterrupted()
                    && scrape.isConfigured() && !cancelled.getAsBoolean()) {
                file = direct(platform, videoUrl, dir, limit);
            }
            return file;
        } finally {
            if (file.isEmpty()) {
                cleanup(dir);
            }
        }
    }

    /**
     * Файл по прямой ссылке — запись статистики из хранилища. Больше лимита Telegram или не скачался — пусто,
     * менеджер получит ссылку. Временную папку удаляет вызывающий через {@link #cleanup(Path)}.
     */
    public Optional<Path> download(String fileUrl, String filename) {
        if (fileUrl == null || fileUrl.isBlank()) {
            return Optional.empty();
        }
        Path dir = workDir();
        if (dir == null) {
            return Optional.empty();
        }
        Optional<Path> file = Optional.empty();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(fileUrl))
                    .timeout(Duration.ofSeconds(properties.getDownloadTimeoutSeconds()))
                    .GET().build();
            file = save(request, dir.resolve(filename), properties.uploadLimit(), "запись");
            return file;
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        } finally {
            if (file.isEmpty()) {
                cleanup(dir);
            }
        }
    }

    private Path workDir() {
        try {
            Path root = Path.of(properties.getWorkDir());
            Files.createDirectories(root);
            return Files.createDirectory(root.resolve(UUID.randomUUID().toString()));
        } catch (IOException e) {
            log.warn("Модерация: нет рабочей папки для видео");
            return null;
        }
    }

    private Optional<Path> ytDlp(String videoUrl, Path dir, long limit) {
        String binary = properties.getYtDlp();
        if (binary == null || binary.isBlank() || ytDlpMissing) {
            return Optional.empty();
        }
        long start = System.nanoTime();
        List<String> command = List.of(binary,
                "--no-playlist", "--no-progress", "--quiet", "--no-warnings",
                "--socket-timeout", "20",
                "--max-filesize", String.valueOf(limit),
                // Телефонный формат: mp4 до 720p, одним файлом либо видео+звук со склейкой в mp4
                "-S", "res:720,ext:mp4:m4a",
                "--merge-output-format", "mp4",
                "-o", dir.resolve("video.%(ext)s").toString(),
                videoUrl);
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(properties.getDownloadTimeoutSeconds(), TimeUnit.SECONDS)) {
                log.warn("Модерация: yt-dlp не уложился в {} с", properties.getDownloadTimeoutSeconds());
                return Optional.empty();
            }
            return completedVideo(dir, limit, process.exitValue());
        } catch (IOException e) {
            ytDlpMissing = true;
            log.warn("Модерация: yt-dlp не запускается, дальше без него");
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                try {
                    process.destroyForcibly().waitFor(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            elapsed("yt-dlp", start);
        }
    }

    private Optional<Path> direct(Platform platform, String videoUrl, Path dir, long limit) {
        Optional<String> fileUrl;
        long start = System.nanoTime();
        try {
            fileUrl = scrape.videoFileUrl(platform, videoUrl);
        } catch (RuntimeException e) {
            log.info("Модерация: ScrapeCreators не дал ссылку на файл");
            return Optional.empty();
        } finally {
            elapsed("ScrapeCreators", start);
        }
        if (fileUrl.isEmpty()) {
            return Optional.empty();
        }
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(fileUrl.get()))
                    .timeout(Duration.ofSeconds(properties.getDownloadTimeoutSeconds()))
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", platform == Platform.TIKTOK ? "https://www.tiktok.com/" : "https://www.instagram.com/")
                    .GET().build();
        } catch (IllegalArgumentException e) {
            log.info("Модерация: некорректная ссылка на файл ролика");
            return Optional.empty();
        }
        return save(request, dir.resolve("direct.mp4"), limit, "ролик");
    }

    private static void elapsed(String stage, long start) {
        log.info("Модерация: время этапа {}, мс={}", stage, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    /** Качает ответ в файл, не больше limit байт; что угодно пошло не так — пусто */
    private Optional<Path> save(HttpRequest request, Path target, long limit, String what) {
        long start = System.nanoTime();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    log.info("Модерация: {} ответил HTTP {}", what, response.statusCode());
                    return Optional.empty();
                }
                long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
                if (length == 0 || length > limit) {
                    return Optional.empty();
                }
                long total = copy(in, target, limit, request.timeout().orElseThrow());
                return total > 0 && (length < 0 || total == length) ? Optional.of(target) : Optional.empty();
            }
        } catch (IOException | IllegalArgumentException e) {
            log.info("Модерация: не скачали файл ({})", what);
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } finally {
            elapsed("прямая ссылка, " + what, start);
        }
    }

    // У ofInputStream таймаут HttpRequest действует до получения заголовков.
    // Закрываем поток только при простое, чтобы не обрезать большие записи при нормальной загрузке.
    private static long copy(InputStream in, Path target, long limit, Duration timeout) throws IOException {
        AtomicLong progress = new AtomicLong(System.nanoTime());
        Thread watchdog = Thread.startVirtualThread(() -> {
            try {
                long left = timeout.toNanos();
                while (left > 0) {
                    TimeUnit.NANOSECONDS.sleep(left);
                    left = timeout.toNanos() - (System.nanoTime() - progress.get());
                }
                log.info("Модерация: прервано зависшее чтение файла");
                in.close();
            } catch (InterruptedException ignored) {
                // Чтение завершилось.
            } catch (IOException ignored) {
                // Основной поток также закроет тело ответа.
            }
        });
        try (OutputStream out = Files.newOutputStream(target)) {
            byte[] buffer = new byte[256 * 1024];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > limit) {
                    return -1;
                }
                progress.set(System.nanoTime());
                out.write(buffer, 0, read);
            }
            return total;
        } finally {
            watchdog.interrupt();
        }
    }

    // После ошибки склейки даже файл с итоговым именем нельзя считать готовым.
    static Optional<Path> completedVideo(Path dir, long limit, int exitCode) {
        if (exitCode != 0) {
            log.info("Модерация: yt-dlp завершился с кодом {}", exitCode);
            return Optional.empty();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(path -> path.getFileName().toString()
                            .matches("(?i)video[.](mp4|webm|mov|mkv|m4v|3gp|flv|avi|ts|mpeg|mpg)"))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> {
                        try {
                            long size = Files.size(path);
                            return size > 0 && size <= limit;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public void cleanup(Path fileOrDir) {
        if (fileOrDir == null) {
            return;
        }
        Path dir = Files.isDirectory(fileOrDir) ? fileOrDir : fileOrDir.getParent();
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // временный файл — подчистит перезапуск контейнера
                }
            });
        } catch (IOException ignored) {
            // папки уже нет
        }
    }
}
