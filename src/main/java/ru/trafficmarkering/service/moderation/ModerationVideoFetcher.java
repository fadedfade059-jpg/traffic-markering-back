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
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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

    Optional<Path> afterPreparationFailed(Candidate key) {
        return fetch(Platform.TIKTOK, key.videoUrl(), true);
    }

    public ModerationVideoFetcher(ModerationProperties properties, ScrapeCreatorsApi scrape) {
        this.properties = properties;
        this.scrape = scrape;
    }

    /** Временная папка с роликом; вызывающий удаляет её через {@link #cleanup(Path)} */
    public Optional<Path> fetch(Platform platform, String videoUrl) {
        return fetch(platform, videoUrl, false);
    }

    private Optional<Path> fetch(Platform platform, String videoUrl, boolean alreadyTried) {
        if (videoUrl == null || videoUrl.isBlank()) {
            return Optional.empty();
        }
        Path dir = workDir();
        if (dir == null) {
            return Optional.empty();
        }
        long limit = properties.uploadLimit();
        Optional<Path> file = alreadyTried ? Optional.empty() : ytDlp(videoUrl, dir, limit);
        if (file.isEmpty() && platform != null && scrape.isConfigured()) {
            file = direct(platform, videoUrl, dir, limit);
        }
        if (file.isEmpty()) {
            cleanup(dir);
        }
        return file;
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
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(fileUrl))
                    .timeout(Duration.ofSeconds(properties.getDownloadTimeoutSeconds()))
                    .GET().build();
        } catch (IllegalArgumentException e) {
            cleanup(dir);
            return Optional.empty();
        }
        Optional<Path> file = save(request, dir.resolve(filename), properties.uploadLimit(), filename);
        if (file.isEmpty()) {
            cleanup(dir);
        }
        return file;
    }

    private Path workDir() {
        try {
            Path root = Path.of(properties.getWorkDir());
            Files.createDirectories(root);
            return Files.createDirectory(root.resolve(UUID.randomUUID().toString()));
        } catch (IOException e) {
            log.warn("Модерация: нет рабочей папки для видео: {}", e.getMessage());
            return null;
        }
    }

    private Optional<Path> ytDlp(String videoUrl, Path dir, long limit) {
        String binary = properties.getYtDlp();
        if (binary == null || binary.isBlank() || ytDlpMissing) {
            return Optional.empty();
        }
        List<String> command = new ArrayList<>(List.of(binary,
                "--no-playlist", "--no-progress", "--quiet", "--no-warnings",
                "--socket-timeout", "20",
                "--max-filesize", String.valueOf(limit),
                // Телефонный формат: mp4 до 720p, одним файлом либо видео+звук со склейкой в mp4
                "-S", "res:720,ext:mp4:m4a",
                "--merge-output-format", "mp4",
                "-o", dir.resolve("video.%(ext)s").toString(),
                videoUrl));
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            ytDlpMissing = true;
            log.warn("Модерация: yt-dlp не запускается ({}), дальше без него", e.getMessage());
            return Optional.empty();
        }
        try {
            if (!process.waitFor(properties.getDownloadTimeoutSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("Модерация: yt-dlp не уложился в {} с", properties.getDownloadTimeoutSeconds());
                return Optional.empty();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        Optional<Path> file = videoIn(dir, limit);
        if (file.isEmpty()) {
            log.info("Модерация: yt-dlp не скачал ролик (код {})", process.exitValue());
        }
        return file;
    }

    private Optional<Path> direct(Platform platform, String videoUrl, Path dir, long limit) {
        Optional<String> fileUrl;
        try {
            fileUrl = scrape.videoFileUrl(platform, videoUrl);
        } catch (RuntimeException e) {
            log.info("Модерация: ScrapeCreators не дал ссылку на файл {}: {}", videoUrl, e.getMessage());
            return Optional.empty();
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
            log.info("Модерация: не скачали файл ролика {}: {}", videoUrl, e.getMessage());
            return Optional.empty();
        }
        return save(request, dir.resolve("direct.mp4"), limit, videoUrl);
    }

    /** Качает ответ в файл, не больше limit байт; что угодно пошло не так — пусто */
    private Optional<Path> save(HttpRequest request, Path target, long limit, String what) {
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                response.body().close();
                log.info("Модерация: файл {} ответил HTTP {}", what, response.statusCode());
                return Optional.empty();
            }
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
                byte[] buffer = new byte[256 * 1024];
                long total = 0;
                int read;
                while ((read = in.read(buffer)) > 0) {
                    total += read;
                    if (total > limit) {
                        log.info("Модерация: файл {} больше {} байт — пришлём ссылкой", what, limit);
                        return Optional.empty();
                    }
                    out.write(buffer, 0, read);
                }
            }
            return Files.size(target) > 0 ? Optional.of(target) : Optional.empty();
        } catch (IOException | IllegalArgumentException e) {
            log.info("Модерация: не скачали файл {}: {}", what, e.getMessage());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static Optional<Path> videoIn(Path dir, long limit) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(path -> path.getFileName().toString().startsWith("video."))
                    .filter(path -> !path.getFileName().toString().endsWith(".part"))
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
