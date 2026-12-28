package ru.trafficmarkering.brand;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded background work. An interrupted worker leaves a reclaimable lease.
 * No originals, audio tracks or input metadata are exposed to the preview player. */
@Component
@Profile("!it")
@RequiredArgsConstructor
@Slf4j
class BrandPreviews {
    private final JdbcTemplate db;
    private final S3Client s3;
    @Value("${s3.bucket}") private String bucket;
    @Value("${studio.ffmpeg:ffmpeg}") private String ffmpeg;
    private final AtomicBoolean running=new AtomicBoolean();
    private final ExecutorService worker=Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("brand-preview").factory());

    @PreDestroy void close() { worker.shutdownNow(); }

    @Scheduled(fixedDelay=5000,initialDelay=3000)
    void tick() {
        if (worker.isShutdown() || !running.compareAndSet(false,true)) return;
        worker.execute(()->{
            try {
                for (int n=0;n<30 && !Thread.currentThread().isInterrupted();n++) {
                    if (!next()) break;
                }
            } catch (RuntimeException e) {
                log.warn("Ошибка очереди превью ({})",e.getClass().getSimpleName());
            } finally { running.set(false); }
        });
    }

    boolean next() {
        var row=db.queryForList("""
                with due as (select id from brand_video where enabled and preview_key is null and (upload_key is not null or legacy_copy is not null)
                    and preview_attempts<3 and preview_due<=now() order by preview_due,created_at
                    limit 1 for update skip locked)
                update brand_video v set preview_attempts=preview_attempts+1,preview_due=now()+interval '5 minutes'
                from due where v.id=due.id returning v.id,coalesce(v.legacy_copy,v.file_key) as file_key,v.legacy_copy
                """);
        if (row.isEmpty()) return false;
        UUID id=(UUID)row.getFirst().get("id");
        String source=(String)row.getFirst().get("file_key");
        String key="brand-previews/"+id+(row.getFirst().get("legacy_copy")==null?"":"-sealed")+".mp4";
        try {
            Path tmp=Files.createTempDirectory("offer-preview-");
            Path input=tmp.resolve("source"),output=tmp.resolve("preview.mp4");
            try {
                s3.getObject(GetObjectRequest.builder().bucket(bucket).key(source).build(),input);
                render(ffmpeg,input,output,source.endsWith(".webm"));
                s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType("video/mp4").build(),
                        RequestBody.fromFile(output));
                db.update("update brand_video set preview_key=? where id=? and coalesce(legacy_copy,file_key)=?",key,id,source);
            } finally {
                Files.deleteIfExists(input);
                Files.deleteIfExists(output);
                Files.deleteIfExists(tmp);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException|RuntimeException e) {
            log.warn("Не удалось сделать превью {} ({})",id,e.getClass().getSimpleName());
        }
        return true;
    }

    static void render(String binary, Path input, Path output, boolean webm) throws IOException,InterruptedException {
        Process process=new ProcessBuilder(binary,"-nostdin","-hide_banner","-v","error","-y",
                "-protocol_whitelist","file","-f",webm?"matroska":"mov","-threads","1","-i",input.toString(),
                "-map","0:v:0","-map_metadata","-1","-map_chapters","-1","-t","2.5","-an","-sn","-dn",
                "-vf","fps=8,scale=240:320:force_original_aspect_ratio=decrease:force_divisible_by=2",
                "-pix_fmt","yuv420p","-c:v","libx264","-preset","veryfast","-crf","29","-threads","1",
                "-movflags","+faststart",output.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(40,TimeUnit.SECONDS) || process.exitValue()!=0 || Files.size(output)==0)
                throw new IOException("Preview encoding failed");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
