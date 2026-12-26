package ru.trafficmarkering.service.moderation;

import lombok.extern.slf4j.Slf4j;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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

    public ModerationVideoFetcher(ModerationProperties properties, ScrapeCreatorsApi scrape) {
        this.properties = properties;
        this.scrape = scrape;
    }

    /** Временная папка с роликом; вызывающий удаляет её через {@link #cleanup(Path)} */
    public Optional<Path> fetch(Platform platform, String videoUrl) {
        if (videoUrl == null || videoUrl.isBlank()) {
            return Optional.empty();
        }
        Path dir = workDir();
        if (dir == null) {
            return Optional.empty();
        }
        long limit = properties.uploadLimit();
        Optional<Path> file = ytDlp(videoUrl, dir, limit);
        if (file.isEmpty() && !Thread.currentThread().isInterrupted() && platform != null && scrape.isConfigured()) {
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
            process = startDownload(new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(dir.resolve("yt-dlp.log").toFile()));
        } catch (IOException e) {
            ytDlpMissing = true;
            log.warn("Модерация: yt-dlp не запускается ({}), дальше без него", e.getMessage());
            return Optional.empty();
        }
        try {
            if (!process.waitFor(properties.getDownloadTimeoutSeconds(), TimeUnit.SECONDS)) {
                terminateDownload(process);
                log.warn("Модерация: yt-dlp не уложился в {} с: {}", properties.getDownloadTimeoutSeconds(), videoUrl);
                return Optional.empty();
            }
        } catch (InterruptedException e) {
            terminateDownload(process);
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        Optional<Path> file = videoIn(dir, limit);
        if (file.isEmpty()) {
            log.info("Модерация: yt-dlp не скачал {} (код {}): {}", videoUrl, process.exitValue(), tail(dir.resolve("yt-dlp.log")));
        }
        return file;
    }

    Process startDownload(ProcessBuilder builder) throws IOException {
        return builder.start();
    }

    private static void terminateDownload(Process process) {
        // Snapshot only this download before the parent exits. Its ffmpeg can still own the log and output.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        var descendants = process.descendants().toList();
        for (var child : descendants.reversed()) {
            if (child.isAlive()) child.destroyForcibly();
        }
        process.destroyForcibly();
        boolean interrupted = false;
        try {
            // One shared limit for the entire tree. A second interrupt must not leave the files locked.
            while (process.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive)) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    log.warn("Модерация: процесс загрузки или его дочерний процесс ещё завершается");
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(10)));
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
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

    private static String tail(Path log) {
        try {
            String text = Files.readString(log).strip();
            return text.length() > 300 ? text.substring(text.length() - 300) : text;
        } catch (IOException e) {
            return "";
        }
    }

    public void cleanup(Path fileOrDir) {
        if (fileOrDir == null) return;
        Path root=Path.of(properties.getWorkDir()).toAbsolutePath().normalize();
        Path input=fileOrDir.toAbsolutePath().normalize();
        // A second cleanup of an already removed directory must never target its parent.
        Path dir=root.equals(input.getParent()) ? input : input.getParent();
        if (dir==null || !root.equals(dir.getParent()) || Files.isSymbolicLink(dir)) return;
        try {
            if (!UUID.fromString(dir.getFileName().toString()).toString().equals(dir.getFileName().toString())) return;
        } catch (IllegalArgumentException ignored) {
            return;
        }
        // Preserve cancellation without aborting bounded Windows handle-release retries.
        boolean interrupted = Thread.interrupted();
        try {
            cleanupPrivateDir(dir);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void cleanupPrivateDir(Path dir) {
        for (int i=0;i<6;i++) {
            if (i>0) {
                try {
                    TimeUnit.MILLISECONDS.sleep(20L << (i-1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (Files.notExists(dir) || Files.isSymbolicLink(dir)) return;
            try {
                List<Path> paths;
                try (Stream<Path> files=Files.walk(dir)) {
                    paths=files.sorted((a,b)->Integer.compare(b.getNameCount(),a.getNameCount())).toList();
                }
                for (Path path:paths) Files.deleteIfExists(path);
                if (Files.notExists(dir)) return;
            } catch (IOException | java.io.UncheckedIOException ignored) {
                // A transient sharing violation is retried above.
            }
        }
        log.warn("Модерация: не удалось удалить временную папку загрузки");
    }
}
