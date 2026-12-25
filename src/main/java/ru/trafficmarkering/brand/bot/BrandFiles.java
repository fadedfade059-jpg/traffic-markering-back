package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.controller.FileController;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static ru.trafficmarkering.brand.bot.BrandChat.*;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.*;

@Component
@RequiredArgsConstructor
final class BrandFiles {
    private final StudioProperties properties;
    private final FileStorage storage;
    private final TelegramClient client;
    private final StudioProfileRepository profiles;
    @Value("${studio.site-url:}") private String siteUrl;
    private final HttpClient http = HttpClient.newHttpClient();
    private final ExecutorService uploads = new ThreadPoolExecutor(1,2,60,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(20),Thread.ofPlatform().daemon().name("brand-upload-",0).factory());
    @PreDestroy void close() { uploads.shutdown(); }

    record Media(long messageId,String fileId,String title,String mime,long size) {}

    static Media media(JsonNode message, boolean photo) {
        var media = message.path("document");
        if (photo && !message.path("photo").isEmpty())
            media = message.path("photo").get(message.path("photo").size()-1);
        else if (!photo && message.has("video")) media = message.path("video");
        String mime = media.path("mime_type").asText(photo ? "image/jpeg" : "video/mp4");
        if (!media.hasNonNull("file_id") || !(photo ? Set.of("image/jpeg","image/png","image/webp")
                : Set.of("video/mp4","video/quicktime","video/webm")).contains(mime))
            throw new IllegalArgumentException(photo ? "Пришлите фото в JPG, PNG или WebP." : "Пришлите видео в MP4, MOV или WebM.");
        String title = str(message,"caption").strip();
        long msg = message.path("message_id").asLong();
        if (title.isBlank()) title = media.path("file_name").asText(photo ? "cover.jpg" : "Ролик " + msg);
        return new Media(msg,str(media,"file_id"),shortText(title,110),mime,media.path("file_size").asLong());
    }

    private long limit(boolean photo) {
        return Math.min(properties.telegramIncomingLimit(),(photo ? 10L : 500L)*1024*1024);
    }

    String upload(BrandChat c,Action a,Media media,boolean cover) {
        return transfer(media,() -> {
            if (cover) return storage.presignUpload("cover." + media.mime.substring(6),media.mime,FileController.CAMPAIGN_PHOTO_PREFIX);
            var target = c.act(a,"upload",Map.of("filename",media.title,"contentType",media.mime));
            return new FileStorage.PresignedUpload(str(target,"uploadUrl"),str(target,"key"));
        });
    }

    String recording(Media media) {
        String extension = switch (media.mime) {
            case "video/quicktime" -> "mov";
            case "video/webm" -> "webm";
            default -> "mp4";
        };
        return transfer(media,() -> storage.presignUpload("proof." + extension,media.mime,FileController.STATS_RECORDING_PREFIX));
    }

    private String transfer(Media media,java.util.function.Supplier<FileStorage.PresignedUpload> presign) {
        long max = limit(media.mime.startsWith("image"));
        if (media.size>max) throw new IllegalArgumentException("Для этого файла используйте сайт.");
        try {
            var temp = Files.createTempFile("brand-telegram-",".tmp");
            try {
                client.download(media.fileId,temp,max);
                var target = presign.get();
                var request = HttpRequest.newBuilder(URI.create(target.uploadUrl())).timeout(Duration.ofMinutes(8))
                        .header("Content-Type",media.mime).PUT(HttpRequest.BodyPublishers.ofFile(temp)).build();
                int status = http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status/100!=2) throw new IOException("Upload HTTP " + status);
                return target.key();
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | TelegramClient.TelegramException e) {
            throw new IllegalArgumentException("Файл не загрузился. Повторите отправку или используйте сайт.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Загрузка прервана.");
        }
    }

    void batch(BrandChat c, Action a, JsonNode input) {
        String op = a.op();
        if (input != null) {
            var state = c.require("abatch");
            if (state.files.size()>=50) throw new IllegalArgumentException("Сначала подтвердите партию из 50 видео.");
            var file = media(input,false);
            if (state.files.stream().noneMatch(it -> it.messageId == file.messageId)) state.files.add(file);
            c.next = state;
            return;
        }
        if (op.equals("abatch")) {
            var it = item(c.view(a),"characters",a.arg(1));
            c.ask(a);
            c.add("Проверить список","areview",a.campaign(),a.arg(1));
            c.add("Отмена","achar",a.campaign(),a.arg(1));
            c.url("Большие файлы на сайте",siteUrl + "/app");
            c.show("<b>" + e(it,"name") + "</b> · загрузка\n\nПрисылайте до 50 видео по одному, документами или альбомом. Подпись станет названием. "
                    + "Лимит файла — " + limit(false)/1024/1024 + " МБ. После отправки нажмите «Проверить список».");
            return;
        }
        var state = c.require("abatch");
        if (!state.action.args().equals(a.args().subList(0,2))) throw new IllegalArgumentException(INVALID);
        if (state.files.isEmpty()) throw new IllegalArgumentException("Сначала пришлите видео в этот чат.");
        state.files.sort(Comparator.comparingLong(Media::messageId));
        if (op.equals("areview") || state.files.size()!=a.number(2)) {
            c.next = state;
            c.add("Подтверждаю права · загрузить " + state.files.size(),"asend",a.campaign(),a.arg(1),state.files.size());
            c.add("Обновить список","areview",a.campaign(),a.arg(1));
            c.add("Отмена","achar",a.campaign(),a.arg(1));
            StringBuilder text = new StringBuilder("<b>Проверьте партию</b>\n");
            for (Media m : state.files) text.append("\n").append(escape(shortText(m.title,48)))
                    .append(m.size > limit(false) ? " · через сайт" : "");
            c.show(text + "\n\nМожно прислать ещё файлы. Подтвердите право на размещение материалов на площадках оффера.");
            return;
        }
        var batch = List.copyOf(state.files);
        c.add("‹ Персонаж","achar",a.campaign(),a.arg(1));
        c.show("Получено видео: " + batch.size() + ". Загружаем файлы, пришлём один общий отчёт.");
        try {
            uploads.execute(() -> process(c,a,batch));
        } catch (RejectedExecutionException e) {
            throw new IllegalArgumentException("Очередь загрузки заполнена. Повторите загрузку позже.");
        }
    }

    private void process(BrandChat c, Action a, List<Media> batch) {
        int ok = 0, duplicates = 0;
        List<String> failed = new ArrayList<>();
        for (Media media : batch) {
            if (!linked(c)) return;
            try {
                String key = upload(c,a,media,false);
                c.act(a,"video",Map.of("key",key,"title",media.title,"characterId",a.arg(1)));
                ok++;
            } catch (RuntimeException e) {
                if (e instanceof IllegalArgumentException && "Этот ролик уже загружен".equals(e.getMessage())) duplicates++;
                else failed.add(escape(shortText(media.title,42)));
            }
        }
        if (!linked(c)) return;
        var rows = new ArrayList<List<Map<String,Object>>>();
        rows.add(List.of(btn("Добавить ещё","abatch",a.campaign(),a.arg(1))));
        rows.add(List.of(btn("К персонажу","achar",a.campaign(),a.arg(1))));
        if (!failed.isEmpty() && siteUrl.startsWith("https://")) rows.add(List.of(urlButton("Загрузить на сайте",siteUrl+"/app")));
        client.sendMessage(c.chat,"Загружено: " + ok + " · дубли: " + duplicates + " · ошибки: " + failed.size()
                + (failed.isEmpty() ? "" : "\n\nОтправьте повторно или через сайт:\n" + String.join("\n",failed)), keyboard(rows),null);
    }

    private boolean linked(BrandChat c) {
        return profiles.findByTelegramId(c.chat).filter(p -> c.owner.getId().equals(p.getUserId())).isPresent();
    }
}
