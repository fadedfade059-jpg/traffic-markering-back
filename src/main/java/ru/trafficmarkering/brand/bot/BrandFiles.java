package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import ru.trafficmarkering.brand.BrandService;
import ru.trafficmarkering.brand.bot.BrandBatchQueue.Batch;
import ru.trafficmarkering.brand.bot.BrandBatchQueue.Item;
import ru.trafficmarkering.brand.bot.BrandBatchQueue.State;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.controller.FileController;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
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

@Slf4j
@Component
@RequiredArgsConstructor
final class BrandFiles {
    private final StudioProperties properties;
    private final FileStorage storage;
    private final TelegramClient client;
    private final StudioProfileRepository profiles;
    private final BrandBatchQueue queue;
    private final BrandService service;
    @Autowired private DeliveryGuard guard = DeliveryGuard.standard();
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

    private String limitLabel(boolean photo) {
        long bytes=limit(photo);
        String exact=String.format(java.util.Locale.US,"%,d",bytes).replace(',',' ')+" байт";
        if (bytes % (1024*1024) == 0) return bytes/(1024*1024)+" МиБ ("+exact+")";
        if (bytes % 1_000_000 == 0) return bytes/1_000_000+" МБ ("+exact+")";
        return exact;
    }

    String proofLimits() {
        return "Запись MP4, MOV или WebM. В этот бот можно прислать до " + limitLabel(false)
                + ". На сайте в карточке задания доступна загрузка до 200 МиБ.";
    }

    void openOffer(BrandChat c,String label) {
        c.url(label,siteUrl+"/app");
    }

    String recording(BrandChat c,Action a,String platform,Media media,boolean legacy) {
        if (media.size>limit(false)) throw new IllegalArgumentException("Файл слишком большой. " + proofLimits());
        return transfer(media,() -> {
            var target = c.act(a,legacy ? "legacyRecording" : "recording",Map.of("jobId",a.arg(1),"platform",platform,"contentType",media.mime));
            return new FileStorage.PresignedUpload(str(target,"uploadUrl"),str(target,"key"));
        });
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
            if (e instanceof TelegramClient.TelegramException telegram && telegram.getCode()==413)
                throw new IllegalArgumentException("Файл слишком большой. В этот бот можно прислать до "
                        + limitLabel(media.mime.startsWith("image")) + ". Для большого файла откройте сайт.");
            throw new IllegalArgumentException("Файл не загрузился. Повторите отправку или используйте сайт.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Загрузка прервана.");
        }
    }

    void pickProfile(BrandChat c, Action a) {
        var offer = c.view(a);
        String cid = id(offer);
        for (var profile : c.page(list(offer,"characters"),a.number(1),
                n -> btn("Страница " + (n+1),"apick",cid,n))) {
            c.add(shortText(str(profile,"name"),39) + " · " + id(profile).substring(0,8)
                    + (profile.path("enabled").asBoolean() ? "" : " · скрыт"),
                    "abatch",cid,id(profile));
        }
        c.add("＋ Добавить профиль","afield",cid);
        c.add("‹ Оффер","aoffer",cid);
        c.show("<b>" + e(offer,"title") + "</b>\n\nДля какого профиля загрузить ролики? Каждая партия попадёт только в выбранный профиль.");
    }

    private void saveDraft(BrandChat c,Prompt state,int token,List<Media> files) {
        if (!linked(c.owner.getId(),c.chat)) throw new IllegalArgumentException(INVALID);
        state.draft=queue.stage(c.owner.getId(),c.chat,state.requestId,state.action.campaign(),
                UUID.fromString(state.action.arg(1)),token,state.draft,files);
        state.batchId=token;
    }

    void cancel(BrandChat c,Action a) {
        var state=c.require("abatch");
        if (!state.action.args().equals(a.args().subList(0,2)) || state.batchId!=a.number(2))
            throw new IllegalArgumentException(INVALID);
        if (state.draft!=null) queue.cancel(c.owner.getId(),c.chat,state.draft);
        state.submitted=true;
    }

    void batch(BrandChat c, Action a, JsonNode input) {
        String op = a.op();
        if (input != null) {
            var state = c.require("abatch");
            var file = media(input,false);
            if (state.files().stream().noneMatch(it -> it.messageId == file.messageId)) {
                if (state.files().size()>=50) throw new IllegalArgumentException("Сначала подтвердите партию из 50 видео.");
                var next = new ArrayList<>(state.files());
                next.add(file);
                next.sort(Comparator.comparingLong(Media::messageId));
                saveDraft(c,state,state.batchId,next);
            }
            c.next = state;
            return;
        }
        if (op.equals("abatch")) {
            var offer = c.view(a);
            var it = item(offer,"characters",a.arg(1));
            var prompt = c.ask(a);
            prompt.value = "Оффер «" + e(offer,"title") + "»\nПрофиль <b>«" + e(it,"name") + "»</b> · " + id(it).substring(0,8);
            c.add("Проверить список","areview",a.campaign(),a.arg(1));
            c.add("Отменить партию","acancel",a.campaign(),a.arg(1),c.next.batchId);
            c.url("Большие файлы на сайте",siteUrl + "/app");
            c.show(prompt.value + "\n\nПрисылайте до 50 видео для этого профиля по одному, документами или альбомом. Подпись станет названием. "
                    + "Лимит файла в боте — " + limitLabel(false) + ". После отправки нажмите «Проверить список». Черновик доступен 30 минут в разделе «Мои загрузки».");
            return;
        }
        review(c,a,c.require("abatch"));
    }

    private void review(BrandChat c,Action a,Prompt state) {
        String op=a.op();
        if (!state.action.args().equals(a.args().subList(0,2))) throw new IllegalArgumentException(INVALID);
        if (state.files().isEmpty()) throw new IllegalArgumentException("Сначала пришлите видео в этот чат.");
        var current = c.view(a);
        var profile = item(current,"characters",a.arg(1));
        state.value = "Оффер «" + e(current,"title") + "»\nПрофиль <b>«" + e(profile,"name") + "»</b> · " + id(profile).substring(0,8);
        var platforms = strings(current,"platforms");
        var scope = PLATFORMS.stream().filter(platforms::contains).toList();
        if (scope.isEmpty()) throw new IllegalArgumentException("Сначала выберите площадки в оффере.");
        boolean changed = !scope.equals(state.allowedPlatforms);
        if (op.equals("areview") || changed || state.files().size()!=a.number(2) || state.batchId!=a.number(3)) {
            int token = changed ? (state.batchId==999999 ? 100000 : state.batchId+1) : state.batchId;
            saveDraft(c,state,token,state.files());
            state.allowedPlatforms = scope;
            c.next = state;
            c.add("Подтверждаю права · загрузить " + state.files().size(),"asend",a.campaign(),a.arg(1),state.files().size(),state.batchId);
            c.add("Обновить список","areview",a.campaign(),a.arg(1));
            c.add("Отменить партию","acancel",a.campaign(),a.arg(1),c.next.batchId);
            c.add("Мои загрузки","aqueue");
            StringBuilder text = new StringBuilder(state.value).append("\n\n<b>Проверьте партию</b>\nЧерновик до ")
                    .append(DATE.format(state.draft.expiresAt())).append(" МСК.\n");
            for (Media m : state.files()) text.append("\n").append(escape(shortText(m.title,48)))
                    .append(m.size > limit(false) ? " · через сайт" : "");
            c.show(text + ("asend".equals(op) ? "\n\nСписок или условия изменились. Проверьте партию заново." : "")
                    + "\n\nМожно прислать ещё файлы. Подтвердите права на размещение на этих площадках — "
                    + String.join(", ",scope.stream().map(BrandChat::label).toList()) + ".");
            return;
        }
        if (!linked(c.owner.getId(),c.chat)) throw new IllegalArgumentException(INVALID);
        if (!queue.submit(c.owner.getId(),c.chat,state.draft,state.value,state.allowedPlatforms))
            throw new IllegalArgumentException(INVALID);
        state.submitted = true;
        c.add("Загрузить для другого профиля","apick",a.campaign());
        c.add("Добавить ещё в этот профиль","abatch",a.campaign(),a.arg(1));
        c.add("Мои загрузки","aqueue");
        c.show(state.value + "\n\nВидео в очереди: " + state.files().size()
                + ". Пришлём один отчёт по всей партии. Уже можно выбрать другой профиль и прислать следующую партию.");
        schedule(state.requestId);
    }

    @Scheduled(fixedDelayString="PT30S",initialDelayString="PT15S")
    void recover() {
        if (guard.restricted() && !client.enabled()) return;
        queue.purgeExpired();
        if (client.enabled()) queue.ready().forEach(this::schedule);
    }

    private void schedule(UUID id) {
        try {
            uploads.execute(() -> {
                try {
                    // Direct confirmation and retry also schedule work outside the recovery sweep.
                    if (guard.restricted() && !client.enabled()) return;
                    queue.claim(id).ifPresent(this::process);
                } catch (RuntimeException e) {
                    // SQL failure: lease expires. Unknown report delivery: consult /brands, no resend.
                    log.warn("Ошибка очереди загрузок Telegram ({})",e.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException full) {
            // Retained by SQL. The next sweep picks it up.
        }
    }

    private boolean linked(long user,long chat) {
        return guard.allowsChat(chat) && profiles.findByTelegramId(chat).filter(p -> Objects.equals(user,p.getUserId())).isPresent();
    }

    private boolean authorized(Batch b) {
        return linked(b.user(),b.chat()) && queue.authorized(b.user(),b.chat(),b.campaign(),b.character());
    }

    private void process(Batch b) {
        var items = b.items();
        for (int i=0; i<items.size(); i++) {
            var item = items.get(i);
            if (!item.pending()) continue;
            if (!authorized(b)) {
                // Relinking must not deliver files or a report to the next owner.
                items.replaceAll(it -> it.pending() ? it.with(State.FAILED) : it);
                queue.save(b,true);
                return;
            }
            var m = item.file();
            if (item.allowedPlatforms().isEmpty()) {
                items.set(i,item.with(State.NEEDS_CONSENT));
            } else if (m.size>limit(false)) {
                items.set(i,item.with(State.TOO_LARGE));
            } else {
                if (item.key()==null) {
                    int index = i;
                    try {
                        String key = transfer(m,() -> {
                            if (!authorized(b)) throw new IllegalArgumentException(INVALID);
                            var target = service.action(b.user(),b.campaign(),"upload",Map.of("filename",m.title,"contentType",m.mime));
                            String objectKey = (String)target.get("key");
                            // Save the key before PUT. A lost response or restart is reconciled via the video API.
                            items.set(index,items.get(index).with(State.PRESIGNED,objectKey));
                            if (!queue.save(b,false)) throw new IllegalStateException("Нет блокировки партии.");
                            return new FileStorage.PresignedUpload((String)target.get("uploadUrl"),objectKey);
                        });
                        item = item.with(State.UPLOADED,key);
                    } catch (RuntimeException e) {
                        item = items.get(i);
                        if (item.key()==null) item = item.with(State.FAILED);
                    }
                    items.set(i,item);
                    // A retry after a lost response must reuse the very same object key.
                    if (!queue.save(b,false)) return;
                }
                if (item.state()==State.UPLOADED || item.state()==State.PRESIGNED) {
                    if (!authorized(b)) {
                        items.replaceAll(it -> it.pending() ? it.with(State.FAILED) : it);
                        queue.save(b,true);
                        return;
                    }
                    try {
                        var receipt=service.action(b.user(),b.campaign(),"video",Map.of("key",item.key(),"title",m.title,
                                "characterId",b.character().toString(),"allowedPlatforms",item.allowedPlatforms()));
                        items.set(i,item.registered(State.OK,receipt,b.character()));
                    } catch (BrandService.DuplicateVideo e) {
                        items.set(i,item.registered(State.DUPLICATE,e.receipt(),b.character()));
                    } catch (RuntimeException e) {
                        if (item.state()==State.PRESIGNED && e instanceof IllegalArgumentException
                                && "Файл не найден в хранилище. Повторите загрузку.".equals(e.getMessage()))
                            items.set(i,item.with(State.FAILED,null));
                        else items.set(i,item.with(e instanceof IllegalArgumentException && "Этот ролик уже загружен".equals(e.getMessage())
                                ? State.DUPLICATE : State.FAILED));
                    }
                }
            }
            if (!queue.save(b,false)) return;
        }
        if (!queue.save(b,true) || !authorized(b)) return;
        var finished = queue.find(b.user(),b.chat(),b.id());
        if (finished.finished() && finished.revision()==b.revision())
            client.sendMessage(b.chat(),summary(finished),keyboard(buttons(finished)),null);
    }

    private static String summary(Batch b) {
        int ok = 0, duplicates = 0, pending = 0;
        List<String> failed = new ArrayList<>();
        for (var item:b.items()) switch (item.state()) {
            case OK -> ok++;
            case DUPLICATE -> duplicates++;
            case NEEDS_CONSENT -> failed.add(escape(shortText(item.file().title,40)) + " · подтвердите заново");
            case FAILED, TOO_LARGE -> failed.add(escape(shortText(item.file().title,40))
                    + (item.state()==State.TOO_LARGE ? " · через сайт" : ""));
            default -> pending++;
        }
        var receipts=new ArrayList<String>();
        for (int i=0;i<b.items().size();i++) {
            var it=b.items().get(i);
            if (it.receipt()!=null) receipts.add((i+1)+". "+(it.state()==State.DUPLICATE?"дубль ":"")+escape(it.receipt()));
        }
        return b.destination() + "\n\nЗагружено: " + ok + " · дубли: " + duplicates + " · ошибки: " + failed.size()
                + (receipts.isEmpty()?"":"\n\nСтрока · ролик · профиль\n"+String.join("\n",receipts))
                + (pending==0 ? "" : "\nВ очереди: " + pending)
                + (failed.isEmpty() ? "" : "\n\nНе загрузились:\n" + String.join("\n",failed));
    }

    private List<List<Map<String,Object>>> buttons(Batch b) {
        var rows = new ArrayList<List<Map<String,Object>>>();
        if (b.retryable()) rows.add(List.of(btn("Повторить ошибки","aretry",b.id(),b.revision())));
        if (!b.finished()) rows.add(List.of(btn("Обновить","areport",b.id())));
        rows.add(List.of(btn("Загрузить для другого профиля","apick",b.campaign())));
        rows.add(List.of(btn("Добавить ещё в этот профиль","abatch",b.campaign(),b.character())));
        rows.add(List.of(btn("К профилю бренда","achar",b.campaign(),b.character())));
        if (b.items().stream().anyMatch(i -> i.state()==State.TOO_LARGE || i.state()==State.FAILED) && siteUrl.startsWith("https://"))
            rows.add(List.of(urlButton("Загрузить на сайте",siteUrl+"/app")));
        rows.add(List.of(btn("Мои загрузки","aqueue")));
        return rows;
    }

    void history(BrandChat c,Action a) {
        long user = c.owner.getId();
        if (!linked(user,c.chat)) throw new IllegalArgumentException(INVALID);
        if ("adraft".equals(a.op())) {
            var draft = queue.restore(user,c.chat,UUID.fromString(a.arg(0)));
            var target = List.of(draft.campaign().toString(),draft.character().toString());
            var state = c.ask(new Action("abatch",target));
            state.requestId=draft.id();
            state.draft=draft;
            state.batchId=draft.batchId();
            // The empty scope forces a new review and invalidates every earlier confirmation.
            review(c,new Action("areview",target),state);
            return;
        }
        if ("aqueue".equals(a.op())) {
            int page = Math.max(a.number(0),0);
            var batches = queue.history(user,c.chat,page);
            if (page>0) c.add("‹ Страница " + page,"aqueue",page-1);
            var drafts = queue.drafts(user,c.chat,page);
            for (var d:drafts.stream().limit(PAGE).toList()) {
                c.add("Восстановить · " + d.character().toString().substring(0,8) + " · " + d.files().size()
                        + " видео · " + d.id().toString().substring(0,8),"adraft",d.id());
            }
            for (var b:batches.stream().limit(PAGE).toList()) {
                String status = !b.finished() ? "В очереди" : b.retryable() ? "Есть ошибки" : "Отчёт";
                c.add(status + " · " + b.character().toString().substring(0,8) + " · "
                        + b.items().size() + " видео · " + b.id().toString().substring(0,8),"areport",b.id());
            }
            if (batches.size()>PAGE || drafts.size()>PAGE) c.add("Страница " + (page+2) + " ›","aqueue",page+1);
            c.menu();
            c.show("<b>Мои загрузки · 24 часа</b>\n"
                    + (drafts.isEmpty() ? "" : "Черновики хранятся 30 минут. Восстановите список и подтвердите права перед загрузкой.\n")
                    + (batches.isEmpty() ? "Пока нет подтверждённых партий."
                    : "Откройте партию, чтобы проверить результат или повторить загрузку неудавшихся файлов."));
            return;
        }
        var batch = queue.find(user,c.chat,UUID.fromString(a.arg(0)));
        if (!authorized(batch)) throw new IllegalArgumentException(INVALID);
        if ("aretry".equals(a.op()) && queue.retry(batch,a.number(1))) {
            schedule(batch.id());
            batch = queue.find(user,c.chat,batch.id());
        }
        c.rows.addAll(buttons(batch));
        c.show(summary(batch));
    }
}
