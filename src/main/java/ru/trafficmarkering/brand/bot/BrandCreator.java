package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.util.VideoUrls;
import ru.trafficmarkering.service.social.SocialAccountService;
import ru.trafficmarkering.service.social.SocialIntegration;
import ru.trafficmarkering.service.social.SocialVerificationService;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static ru.trafficmarkering.brand.bot.BrandChat.*;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;

@Component
@RequiredArgsConstructor
final class BrandCreator {
    private final SocialIntegration social;
    private final SocialVerificationService verification;
    private final SocialAccountService accounts;
    private final BrandFiles files;
    private static final DateTimeFormatter PROOF_TIME =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(DATE.getZone());
    private static final String PROOF_NOTICE = "Если источник не ответит, для проверки нужен первичный архив статистики"
            + " с ID публикации и временем замера до секунды. Запись текущего счётчика за прошлую дату не подходит."
            + " Без архива задание останется на ручной проверке, без автоматического отказа или начисления.";

    void handle(BrandChat c, Action a, JsonNode input) {
        String text = str(input == null ? c.json.nullNode() : input, "text").strip();
        switch (a.op()) {
            case "offer" -> catalog(c,c.view(a),a.number(1));
            case "char" -> character(c,c.view(a),a.arg(1));
            case "profiles" -> profiles(c,c.view(a),a);
            case "connect" -> connect(c,a,text);
            case "verify" -> {
                var state = c.require("verify");
                if (!a.args().subList(0,3).equals(state.action.args()) || a.number(3)!=state.batchId)
                    throw new IllegalArgumentException(INVALID);
                var account = verification.confirm(slug(a.number(2)),state.value);
                bind(c,a,a.arg(1),account.id().toString());
            }
            case "bind" -> {
                var state = c.require("profiles");
                if (!a.campaign().equals(state.action.campaign()) || a.number(2)!=state.batchId) throw new IllegalArgumentException(INVALID);
                bind(c,a,state.action.arg(1),a.arg(1));
            }
            case "unhook" -> {
                var v = c.view(a);
                var p = item(v,"profiles",a.arg(1));
                var pending = c.ask(a);
                c.add("Архивировать","remove",id(v),id(p),pending.batchId);
                c.add("Отмена","char",id(v),str(p,"characterId"));
                c.show("Перенести аккаунт " + e(p,"username") + " в архив этого оффера? История и сроки выданных работ сохранятся. Для другого профиля бренда понадобится отдельный аккаунт в соцсети.");
            }
            case "remove" -> {
                var state = c.require("unhook");
                if (!a.args().subList(0,2).equals(state.action.args()) || a.number(2)!=state.batchId)
                    throw new IllegalArgumentException(INVALID);
                catalog(c,c.act(a,"archive",Map.of("profileId",a.arg(1))),0);
            }
            case "plan" -> plan(c,c.view(a),a);
            case "options","more" -> options(c,c.view(a),a);
            case "book" -> {
                var state = c.previous;
                if (state==null || !Objects.equals(state.messageId,c.messageId) || !"options".equals(state.action.op())
                        || !state.action.campaign().equals(a.campaign()) || state.action.number(2)!=a.number(2)
                        || state.batchId!=a.number(3)) {
                    var current = c.view(a);
                    var existing = list(current,"jobs").stream().filter(j -> a.arg(1).equals(str(j,"videoId"))).findFirst();
                    if (existing.isPresent()) job(c,current,existing.get());
                    else catalog(c,current,0);
                    return;
                }
                var v = c.act(a,"reserve",Map.of("characterId",state.action.arg(1),"platforms",selected(a.number(2)),"videoId",a.arg(1)));
                var job = list(v,"jobs").stream().filter(j -> a.arg(1).equals(str(j,"videoId"))).findFirst().orElseThrow();
                job(c,v,job);
            }
            case "jobs" -> jobs(c,c.view(a),a.number(1));
            case "job" -> {
                var v = c.view(a);
                job(c,v,item(v,"jobs",a.arg(1)));
            }
            case "post" -> {
                var current = c.view(a);
                var task = item(current,"jobs",a.arg(1));
                if (!choosing(task)) {
                    job(c,current,task);
                    return;
                }
                String p = PLATFORMS.get(a.number(2));
                if (input == null) {
                    c.ask(a);
                    c.add("‹ Задание","job",a.campaign(),a.arg(1));
                    c.show("Пришлите ссылку на вашу публикацию в " + label(p)
                            + ". Проверим аккаунт и время выхода. Выберите одну ссылку и зафиксируйте замер в срок, даже если сверка ещё идёт.");
                } else {
                    if (!text.startsWith("https://")) throw new IllegalArgumentException("Отправьте одну ссылку на опубликованное видео.");
                    var v = c.act(a,"publish",Map.of("jobId",a.arg(1),"platform",p,"url",text));
                    job(c,v,item(v,"jobs",a.arg(1)));
                }
            }
            case "check" -> confirm(c,c.view(a),a);
            case "reconfirm" -> reconfirm(c,c.view(a),a);
            case "reconnect" -> reconnect(c,c.view(a),a);
            case "proof" -> proof(c,c.view(a),a,input);
            case "pay" -> {
                var current = c.view(a);
                var task = item(current,"jobs",a.arg(1));
                var prompt = c.previous;
                if (prompt==null || !Objects.equals(prompt.messageId,c.messageId)
                        || !"check".equals(prompt.action.op()) || !a.args().subList(0,3).equals(prompt.action.args())
                        || prompt.batchId!=a.number(3) || !choosing(task)) {
                    job(c,current,task);
                    return;
                }
                JsonNode v;
                try {
                    v = c.act(a,"pay",Map.of("jobId",a.arg(1),"platform",PLATFORMS.get(a.number(2)),
                            "quoteId",prompt.value));
                } catch (IllegalArgumentException changed) {
                    if (!"Сумма изменилась. Обновите расчёт и подтвердите заново".equals(changed.getMessage())) throw changed;
                    refreshQuote(c,a,changed.getMessage());
                    return;
                }
                job(c,v,item(v,"jobs",a.arg(1)));
            }
            default -> throw new IllegalArgumentException(INVALID);
        }
    }

    private static String limits(JsonNode v) {
        return "Без подтверждённой ссылки: " + e(v,"pending") + " из 3. Место освобождается после подтверждения первого поста. Резерв сохраняется."
                + (v.hasNonNull("blockedUntil") ? "\nНовые выдачи приостановлены до " + date(v,"blockedUntil") + " МСК." : "");
    }

    private void catalog(BrandChat c, JsonNode v, int page) {
        var characters = list(v,"characters");
        characters.removeIf(it -> !it.path("enabled").asBoolean(true));
        characters.sort(Comparator.comparingInt((JsonNode it) -> it.path("available").asInt()).reversed());
        c.add("Мои задания · " + v.path("jobs").size(),"jobs",id(v));
        String text = "<b>" + e(v,"title") + "</b>\n" + limits(v) + "\n\n<b>Профили и контент</b>\n";
        for (var it : c.page(characters,page,n -> btn("Страница " + (n+1),"offer",id(v),n))) {
            c.add(str(it,"name") + " · доступно " + str(it,"available") + " · " + money(it,"rate") + " за 1 000","char",id(v),id(it));
            text += "<b>" + escape(shortText(str(it,"name"),55)) + "</b> · выбрали " + e(it,"chosen")
                    + " · активны за 7 дней " + e(it,"active") + "\n";
        }
        c.menu();
        c.show(text + (characters.isEmpty() ? "Пока нет доступных профилей бренда." : ""));
    }

    private void character(BrandChat c, JsonNode v, String charId) {
        var it = item(v,"characters",charId);
        String text = "Профиль бренда · <b>" + e(it,"name") + "</b> · " + money(it,"rate") + " за 1 000\n"
                + "Выбрали " + e(it,"chosen") + " · активны за 7 дней " + e(it,"active")
                + "\nДоступно роликов: " + e(it,"available") + " · пополнение " + date(it,"lastUpload") + " МСК\n\n"
                + "<b>Описание</b>\n" + escape(shortText(str(it,"bio"),600)) + "\n"
                + escape(shortText(str(it,"examples"),600)) + "\n\n<b>Условия</b>\n"
                + escape(shortText(str(it,"instructions"),1400))
                + "\n\nОформите аккаунт в соцсети по правилам бренда. Добавьте рекламную маркировку. Если контент создан с помощью ИИ, укажите это.";
        int n = 0;
        for (String avatar : strings(it,"avatars")) c.url("Скачать аватар " + (++n),avatar);
        boolean bound = false;
        for (var profile : list(v,"profiles")) if (charId.equals(str(profile,"characterId"))) {
            bound = true;
            c.add(label(str(profile,"platform")) + " · " + str(profile,"username") + " — в архив","unhook",id(v),id(profile));
        }
        c.add("＋ Привязать аккаунт в соцсети","profiles",id(v),charId);
        if (!v.path("active").asBoolean(true)) text += "\n\nНовые выдачи приостановлены. Задания и сроки сохранены.";
        else if (v.path("pending").asInt()>=3 || v.hasNonNull("blockedUntil")) text += "\n\n" + limits(v);
        else if (it.path("available").asInt()==0) text += "\n\nДоступных роликов пока нет. Можно привязать аккаунт и вернуться позже.";
        else if (bound) c.add("Выбрать ролик","plan",id(v),charId,0);
        c.add("Мои задания","jobs",id(v));
        c.add("‹ Профили и контент","offer",id(v));
        c.show(text);
    }

    private void profiles(BrandChat c, JsonNode v, Action a) {
        var cid = id(v);
        var state = c.ask(a);
        var eligible = list(v,"accounts").stream().filter(it -> PLATFORMS.contains(str(it,"platform"))
                && strings(v,"platforms").contains(str(it,"platform"))).toList();
        for (var it : c.page(eligible,a.number(2),n -> btn("Страница " + (n+1),"profiles",cid,a.arg(1),n))) {
            c.add(label(str(it,"platform")) + " · " + str(it,"username"),"bind",cid,id(it),state.batchId);
        }
        for (String p : strings(v,"platforms")) if (PLATFORMS.contains(p))
            c.add("＋ Подключить " + label(p),"connect",cid,a.arg(1),PLATFORMS.indexOf(p));
        c.add("‹ Профиль бренда","char",cid,a.arg(1));
        c.show("Профиль бренда · <b>" + e(item(v,"characters",a.arg(1)),"name")
                + "</b>\nВыберите подтверждённый аккаунт в соцсети или подключите новый. Для каждого профиля бренда нужен отдельный аккаунт. Не отправляйте пароли или коды входа.");
    }

    private static String slug(int platform) { return List.of("tiktok","instagram","youtube").get(platform); }

    private void connect(BrandChat c, Action a, String text) {
        String platform = slug(a.number(2));
        if (!social.scrape()) {
            c.url("Подключить аккаунт",accounts.authorize(platform).authorizationUrl());
            c.add("Обновить список","profiles",a.campaign(),a.arg(1));
            c.show("После входа на площадке обновите список и выберите аккаунт.");
        } else if (text.isEmpty()) {
            c.ask(a);
            c.add("Отмена","profiles",a.campaign(),a.arg(1));
            c.show("Отправьте ссылку на аккаунт или @ник в " + label(PLATFORMS.get(a.number(2))) + ".");
        } else {
            var code = verification.start(platform,text);
            var state = c.ask(new Action("verify",a.args()));
            state.value = text;
            c.add("Проверить и привязать","verify",a.campaign(),a.arg(1),a.number(2),state.batchId);
            c.add("Отмена","profiles",a.campaign(),a.arg(1));
            c.show("Добавьте <code>" + escape(code.code()) + "</code> в " + escape(code.codePlacement()) + " "
                    + escape(code.displayName()) + ". Сохраните изменения и нажмите кнопку.");
        }
    }

    private void bind(BrandChat c, Action a, String charId, String accountId) {
        character(c,c.act(a,"bind",Map.of("characterId",charId,"accountId",accountId)),charId);
    }

    private void plan(BrandChat c, JsonNode v, Action a) {
        int mask = a.number(2);
        for (var profile : list(v,"profiles")) {
            String p = str(profile,"platform");
            if (!a.arg(1).equals(str(profile,"characterId")) || !PLATFORMS.contains(p) || !strings(v,"platforms").contains(p)) continue;
            c.add(((mask & bit(p)) != 0 ? "✓ " : "") + label(p) + " · " + str(profile,"username"),
                    "plan",id(v),a.arg(1),mask ^ bit(p));
        }
        if (mask != 0) c.add("Показать варианты","options",id(v),a.arg(1),mask);
        c.add("‹ Профиль бренда","char",id(v),a.arg(1));
        c.show("<b>Где планируете публикацию?</b>\nОтметьте одну или несколько площадок. Для оплаты выберете одну ссылку позже.\n\n" + limits(v));
    }

    private void options(BrandChat c, JsonNode v, Action a) {
        List<String> platforms = selected(a.number(2));
        var it = item(v,"characters",a.arg(1));
        var cfg = v.path("config");
        int offset = a.number(3);
        var choices = c.act(a,"options",Map.of("characterId",a.arg(1),"platforms",platforms,"offset",offset));
        var videos = list(choices,"options");
        var state = c.ask(new Action("options",a.args()));
        String text = "<b>" + e(it,"name") + "</b> · " + String.join(", ", platforms.stream().map(BrandChat::label).toList())
                + "\n" + money(it,"rate") + " за 1 000 · максимум " + money(cfg,"cap") + " за ролик"
                + (cfg.path("minViews").asLong()>0 ? "\nМинимум просмотров: " + e(cfg,"minViews") : "")
                + (cfg.path("maxViews").asLong()>0 ? "\nОплатим до " + e(cfg,"maxViews") + " просмотров" : "")
                + (cfg.path("awarded").asBoolean() ? "\nБонус за серию уже начислен."
                    : cfg.path("bonus").asLong()>0 ? "\nБонус " + money(cfg,"bonus") + " за " + e(cfg,"goal")
                    + " одобренных работ. Одобрено: " + cfg.path("approved").asInt() : "")
                + "\n24 часа на публикацию и отправку ссылок. Срок расчёта от " + e(cfg,"delay") + " до 168 часов после выхода."
                + "\n\n" + escape(shortText(str(it,"instructions"),1800)) + "\n\n" + limits(v);
        if (choices.hasNonNull("available")) text += "\nДоступно для выбранных площадок: " + e(choices,"available");
        int n = 0;
        for (var video : videos) {
            c.url("Превью " + (++n) + " · " + shortText(str(video,"title"),40),str(video,"previewUrl"));
            if (str(video,"previewUrl").isBlank()) {
                text += "\n" + n + ". " + escape(shortText(str(video,"title"),40))
                        + ("FAILED".equals(str(video,"previewStatus")) ? " · превью недоступно" : " · готовим превью");
            }
            c.add("Взять ролик " + n + " · " + str(video,"title"),"book",id(v),id(video),a.number(2),state.batchId);
        }
        if (videos.stream().anyMatch(video->str(video,"previewUrl").isBlank()))
            c.add("Обновить превью","more",id(v),a.arg(1),a.number(2),offset);
        if (choices.path("hasMore").asBoolean()) c.add("Ещё варианты","more",id(v),a.arg(1),a.number(2),offset+3);
        if (offset>0) c.add("В начало списка","options",id(v),a.arg(1),a.number(2));
        c.add("‹ Площадки","plan",id(v),a.arg(1),a.number(2));
        c.show(text + (videos.isEmpty() ? "\n\nДля выбранных площадок пока нет доступных видео." : ""));
    }

    private static boolean onHold(JsonNode job) {
        return !str(job,"eligibilityHold").isBlank() || job.path("reconnectRequired").asBoolean();
    }

    private static boolean legacyProof(JsonNode job) {
        return "SUBMITTED".equals(str(job,"status")) && job.path("legacyProofRequired").asBoolean();
    }

    private static String publicationId(JsonNode job) {
        String platform = str(job,"selectedPlatform");
        if (!PLATFORMS.contains(platform)) return "";
        for (var link : list(job,"links")) if (platform.equals(str(link,"platform"))) {
            if (!str(link,"videoKey").isBlank()) return str(link,"videoKey");
            return Objects.toString(VideoUrls.videoKey(Platform.valueOf(platform),str(link,"url")),"");
        }
        return "";
    }

    private static String proofDetails(JsonNode job) {
        String key = publicationId(job);
        return (key.isBlank() ? "" : "\nID публикации: <code>" + escape(key) + "</code>")
                + (job.hasNonNull("capturedAt") ? "\nВремя фиксации "
                    + PROOF_TIME.format(Instant.parse(str(job,"capturedAt"))) + " МСК" : "");
    }

    private void proof(BrandChat c, JsonNode state, Action a, JsonNode input) {
        var current = item(state,"jobs",a.arg(1));
        String platform = str(current,"selectedPlatform");
        boolean legacy = legacyProof(current);
        var prompt = new Action("proof",List.of(id(state),id(current),legacy ? "legacy" : "current",
                platform,str(current,"capturedAt"),str(current,"views"),publicationId(current),str(current,"claimedViews")));
        // A pending upload belongs to one exact measurement and one kind of evidence.
        if (onHold(current) || !PLATFORMS.contains(platform) || !legacy && !"REVIEW".equals(str(current,"status"))
                || (input == null ? legacy != (a.args().size()==3 && "legacy".equals(a.arg(2))) : !a.equals(prompt))) {
            job(c,state,current);
            return;
        }
        if (input == null) {
            c.ask(prompt);
            files.openOffer(c,"Открыть Offer на сайте");
            c.add("Отмена","job",a.campaign(),a.arg(1));
            c.show("Пришлите исходную запись экрана из архива статистики · " + label(platform) + "."
                    + proofDetails(current)
                    + (legacy ? "\nЭтот замер уже подан. Число просмотров вводить не нужно. Новая заявка не создаётся."
                        : current.hasNonNull("claimedViews")
                        ? "\nЗаявлено просмотров: " + e(current,"claimedViews") + ". Число уже сохранено. Пришлите запись без подписи."
                        : "\nВ подписи к видео укажите число просмотров цифрами, например <code>12345</code>.")
                    + "\nТекущая статистика за прошлую дату не подходит. Если архива нет, дождитесь ручной проверки."
                    + "\n" + files.proofLimits());
            return;
        }
        var args = new HashMap<String,Object>();
        args.put("jobId",id(current));
        args.put("platform",platform);
        if (!legacy) {
            String views = str(input,"caption").replaceAll("\\s+","");
            if (current.hasNonNull("claimedViews")) {
                String saved = str(current,"claimedViews");
                if (!views.isEmpty() && !saved.equals(views))
                    throw new IllegalArgumentException("Сохранённое число просмотров изменить нельзя. Отправьте запись без подписи.");
                views = saved;
            }
            if (!views.matches("[0-9]{1,12}") || Long.parseLong(views)>100000000000L)
                throw new IllegalArgumentException("Отправьте запись экрана и укажите число просмотров в подписи к видео.");
            args.put("claimedViews",Long.parseLong(views));
        }
        args.put("recordingKey",files.recording(c,a,platform,BrandFiles.media(input,false),legacy));
        var updated = c.act(a,legacy ? "replaceRecording" : "pay",args);
        job(c,updated,item(updated,"jobs",a.arg(1)));
    }

    private static boolean choosing(JsonNode job) {
        return !onHold(job) && !job.path("awaitingMatch").asBoolean() && !job.hasNonNull("revised")
                && Set.of("RESERVED","INSPECTION","PUBLISHED").contains(str(job,"status"));
    }

    private static String status(JsonNode it) {
        if (it.path("reconnectRequired").asBoolean()) return "Нужно восстановить связь";
        if (it.path("awaitingMatch").asBoolean()) return "Ждём сверки";
        return switch(str(it,"status")) {
            case "RESERVED" -> it.path("links").isEmpty() ? "Нужна ссылка" : "Сверяем публикацию";
            case "INSPECTION" -> "Проверка публикации";
            case "PUBLISHED" -> it.hasNonNull("revised") ? "Подтвердите сумму" : "Выбрать ссылку";
            case "SUBMITTED" -> legacyProof(it) ? "Нужна исходная запись" : "На модерации";
            case "APPROVED" -> "Одобрено";
            case "REJECTED" -> "Отклонено";
            case "EXPIRED" -> "Бронь истекла";
            case "CLOSED" -> "Закрыто";
            case "REVIEW" -> "На проверке";
            default -> "Уточняем статус";
        };
    }

    private void jobs(BrandChat c, JsonNode v, int page) {
        var jobs = list(v,"jobs");
        jobs.sort(Comparator.comparingInt(it -> switch (str(it,"status")) {
            case "RESERVED", "INSPECTION" -> 0;
            case "PUBLISHED", "REVIEW" -> 1;
            default -> 2;
        }));
        for (var job : c.page(jobs,page,n -> btn("Страница " + (n+1),"jobs",id(v),n)))
            c.add(status(job) + " · " + str(job,"title"),"job",id(v),id(job));
        c.add("‹ Профили и контент","offer",id(v));
        c.show("<b>Мои задания · " + e(v,"title") + "</b>\n\n" + limits(v)
                + (jobs.isEmpty() ? "\n\nЗаданий пока нет." : ""));
    }

    private void job(BrandChat c, JsonNode v, JsonNode job) {
        job(c,v,job,"");
    }

    private void job(BrandChat c, JsonNode v, JsonNode job,String notice) {
        String cid = id(v), jid = id(job);
        boolean awaiting = job.path("awaitingMatch").asBoolean();
        boolean held = onHold(job);
        boolean legacy = legacyProof(job);
        boolean revised = !held && !awaiting && "PUBLISHED".equals(str(job,"status")) && job.hasNonNull("revised");
        boolean open = choosing(job) && Set.of("RESERVED","PUBLISHED").contains(str(job,"status"));
        boolean inspecting = !awaiting && "INSPECTION".equals(str(job,"status"));
        var character = list(v,"characters").stream().filter(it -> id(it).equals(str(job,"characterId"))).findFirst();
        String text = notice + "<b>" + e(job,"title") + "</b>\n" + status(job)
                + " · " + money(job,"rate") + " за 1 000 · до " + money(job,"cap") + "\n"
                + (job.hasNonNull("selectedPlatform") ? "\nВыбрано: " + label(str(job,"selectedPlatform")) : "")
                + (job.hasNonNull("views") ? " · " + e(job,"views") + " просмотров" : "")
                + ("APPROVED".equals(str(job,"status")) ? "\nНачислено: " + money(job,"earned")
                    + (job.path("bonusPaid").asLong()>0 ? " · бонус " + money(job,"bonusPaid") : "") : "");
        if (awaiting) text += "\n\nЗамер сохранён. Ждём сверки с исходником, начисления нет. Место и резерв сохранены.";
        if (!str(job,"reviewReason").isBlank()) text += "\nКомментарий проверки: " + escape(shortText(str(job,"reviewReason"),600));
        if (legacy || "REVIEW".equals(str(job,"status"))) text += proofDetails(job);
        else if (job.hasNonNull("capturedAt")) text += "\nВремя фиксации " + date(job,"capturedAt") + " МСК";
        if (job.path("bonus").asLong()>0) text += "\nБонус серии " + money(job,"bonus") + " за " + e(job,"goal") + " одобрений";
        if (revised) {
            var revision = job.path("revised");
            text += "\n\nПосле сверки изменился применяемый лимит просмотров. Ссылка и замер уже поданы в срок."
                    + "\nНовая сумма до комиссии: <b>" + money(revision,"amount") + "</b>."
                    + " Подтвердите новый расчёт. Повторно отправлять ссылку или делать замер не нужно.";
            if (PLATFORMS.contains(str(job,"selectedPlatform")) && job.hasNonNull("capturedAt") && job.hasNonNull("views")
                    && revision.path("amount").isIntegralNumber() && !str(revision,"quoteId").isBlank()) {
                var prompt = c.ask(revisionPrompt(v,job));
                // Два UUID и шестизначный идентификатор в base36 помещаются в 64 байта Telegram.
                c.add("Подтвердить новую сумму","reconfirm",cid,jid,Integer.toString(prompt.batchId,36));
            }
        }
        if (inspecting && job.path("links").isEmpty())
            text += "\n\nНе удалось автоматически проверить публикацию. Если вы разместили ролик в срок, прикрепите ссылку для проверки.";
        boolean withinBooking = open && Instant.now().isBefore(Instant.parse(str(job,"expiresAt")));
        if (open) {
            if (withinBooking) c.url("Скачать исходник",str(job,"downloadUrl"));
            String instructions = job.hasNonNull("instructions") ? str(job,"instructions")
                    : character.map(it -> str(it,"instructions")).orElse("");
            text += "\nВремя московское. " + (withinBooking ? "Публикация до " : "Бронь завершилась ") + date(job,"expiresAt")
                    + "\n" + escape(shortText(instructions,1000))
                    + "\n\nПрикрепите все размещения. После этого выберите одну ссылку для оплаты до конца 7-х суток. Без подачи оплаты не будет.";
        }
        if (held) {
            text += "\n\n" + switch (str(job,"eligibilityHold")) {
                case "BLOCKED" -> "Антифрод приостановил рассмотрение замера.";
                case "BELOW_MIN" -> "После применения лимита оплачиваемых просмотров меньше минимума по условиям задания.";
                case "OWNERSHIP" -> "Нужно подтвердить право на исходный аккаунт.";
                default -> "Замер требует дополнительной проверки.";
            } + " Ждём решения. Замер и резерв сохранены, начисления нет. Повторная подача не требуется.";
            if (job.path("reconnectRequired").asBoolean() && PLATFORMS.contains(str(job,"selectedPlatform"))) {
                text += "\n\nВ той же учётной записи Offer подтвердите исходный аккаунт "
                        + label(str(job,"selectedPlatform")) + ". Нужен активный аккаунт с тем же ID на площадке."
                        + " Затем нажмите «Восстановить связь».";
                files.openOffer(c,"Открыть Offer на сайте");
                var prompt = c.ask(reconnectPrompt(v,job));
                c.add("Восстановить связь","reconnect",cid,jid,Integer.toString(prompt.batchId,36));
            }
            if ("OWNERSHIP".equals(str(job,"eligibilityHold")) || job.path("reconnectRequired").asBoolean())
                text += "\nПосле восстановления связи администратор отдельно проверит задание в кабинете.";
        } else if (legacy) {
            if (job.path("proofIssue").isTextual() && !str(job,"proofIssue").isBlank())
                text += "\nПричина: " + escape(shortText(str(job,"proofIssue"),300));
            text += "\n\nПовторно приложите исходную запись экрана из архива к уже поданному замеру."
                    + " Заявка, время и просмотры сохранятся. Если архива нет, дождитесь ручной проверки."
                    + " Автоматического отказа или начисления не будет.";
            text += "\n" + files.proofLimits();
            c.add("Приложить исходную запись","proof",cid,jid,"legacy");
        } else if ("REVIEW".equals(str(job,"status"))) {
            if (job.hasNonNull("claimedViews")) text += "\nЗаявлено просмотров: " + e(job,"claimedViews")
                    + ". Для повторной проверки сохранится это число.";
            if (job.path("proofIssue").isTextual() && !str(job,"proofIssue").isBlank())
                text += "\nПричина: " + escape(shortText(str(job,"proofIssue"),300));
            text += "\n\nНе удалось получить статистику автоматически. Срок подачи сохранён."
                    + " Приложите запись экрана из первичного архива со счётчиком на момент подачи."
                    + " Без архива задание останется на ручной проверке, без автоматического отказа или начисления.";
            text += "\n" + files.proofLimits();
            c.add("Приложить запись экрана","proof",cid,jid);
        } else if (choosing(job) && !job.path("links").isEmpty()) {
            text += "\n\n" + PROOF_NOTICE;
        }
        List<String> remaining = new ArrayList<>(strings(job,"platforms"));
        for (var link : list(job,"links")) {
            String p = str(link,"platform");
            remaining.remove(p);
            if ((revised || held || legacy) && !p.equals(str(job,"selectedPlatform"))) continue;
            c.url("Открыть публикацию · " + label(p),str(link,"url"));
            if (revised || held || legacy) continue;
            text += "\n\n<b>" + label(p) + "</b> · выход " + date(link,"publishedAt") + " МСК"
                    + "\nПодача с " + date(link,"opensAt") + " до " + date(link,"deadline") + " МСК"
                    + (link.hasNonNull("views") ? "\nПредварительно: " + e(link,"views") + " просмотров" : "");
            if (!verified(link) && choosing(job)) text += "\nСверяем пост с исходником, место и резерв сохранены. Зафиксируйте замер до конца срока.";
            if (choosing(job) && payable(link))
                c.add("Выбрать для оплаты · " + label(p),"check",cid,jid,PLATFORMS.indexOf(p));
        }
        if (choosing(job) && (inspecting || withinBooking || "PUBLISHED".equals(str(job,"status")))) {
            if (!withinBooking && !remaining.isEmpty())
                text += "\n\nДобавить можно только ссылку на пост, вышедший в течение 24 часов брони.";
            for (String p : remaining) c.add("Я опубликовал · " + label(p),"post",cid,jid,PLATFORMS.indexOf(p));
        }
        c.add("Обновить","job",cid,jid);
        c.add("‹ Мои задания","jobs",cid);
        c.menu();
        c.show(text);
    }

    private static Action reconnectPrompt(JsonNode v, JsonNode job) {
        return new Action("reconnect",List.of(id(v),id(job),str(job,"status"),str(job,"selectedPlatform"),
                str(job,"eligibilityHold"),str(job,"capturedAt"),publicationId(job)));
    }

    private void reconnect(BrandChat c,JsonNode v,Action a) {
        var current = item(v,"jobs",a.arg(1));
        var prompt = c.previous;
        if (!current.path("reconnectRequired").asBoolean() || prompt==null || !Objects.equals(prompt.messageId,c.messageId)
                || a.args().size()!=3 || !Integer.toString(prompt.batchId,36).equals(a.arg(2))
                || !reconnectPrompt(v,current).equals(prompt.action)) {
            job(c,v,current);
            return;
        }
        JsonNode updated;
        String note;
        try {
            updated = c.act(a,"reconnect",Map.of("jobId",id(current),"platform",str(current,"selectedPlatform")));
            note = item(updated,"jobs",a.arg(1)).path("reconnectRequired").asBoolean()
                    ? "" : "Связь с исходным аккаунтом восстановлена.\n\n";
        } catch (IllegalArgumentException changed) {
            updated = c.view(a);
            note = escape(shortText(Objects.toString(changed.getMessage(),INVALID),350)) + "\n\n";
        }
        job(c,updated,item(updated,"jobs",a.arg(1)),note);
    }

    private static Action revisionPrompt(JsonNode v, JsonNode job) {
        var revision = job.path("revised");
        return new Action("reconfirm",List.of(id(v),id(job),str(job,"selectedPlatform"),str(revision,"quoteId"),
                str(revision,"amount"),str(job,"capturedAt"),str(job,"views")));
    }

    private void reconfirm(BrandChat c, JsonNode v, Action a) {
        var task = item(v,"jobs",a.arg(1));
        var prompt = c.previous;
        if (prompt == null || !Objects.equals(prompt.messageId,c.messageId)
                || a.args().size()!=3 || !Integer.toString(prompt.batchId,36).equals(a.arg(2))
                || onHold(task) || !"PUBLISHED".equals(str(task,"status")) || task.path("awaitingMatch").asBoolean()
                || !task.hasNonNull("revised") || !revisionPrompt(v,task).equals(prompt.action)) {
            job(c,v,task);
            return;
        }
        // Срок проверялся при первоначальной подаче. Не запрашиваем новый замер.
        JsonNode updated;
        try {
            updated = c.act(a,"reconfirm",Map.of("jobId",id(task),"platform",str(task,"selectedPlatform"),
                    "quoteId",str(task.path("revised"),"quoteId")));
        } catch (IllegalArgumentException changed) {
            updated = c.view(a);
        }
        job(c,updated,item(updated,"jobs",a.arg(1)));
    }

    private static boolean verified(JsonNode link) {
        return !link.has("verified") || link.path("verified").asBoolean();
    }

    private static boolean payable(JsonNode link) {
        Instant now = Instant.now();
        JsonNode quote = link.path("quote");
        if (quote.path("unavailable").asBoolean() && quote.hasNonNull("expiresAt")
                && now.isBefore(Instant.parse(str(quote,"expiresAt")))) return true;
        return !now.isBefore(Instant.parse(str(link,"opensAt"))) && now.isBefore(Instant.parse(str(link,"deadline")));
    }

    private void refreshQuote(BrandChat c, Action a, String message) {
        // Clear the previous selection. Fetch and confirm a new quote only through explicit clicks.
        c.next = null;
        c.add("Обновить расчёт","check",a.campaign(),a.arg(1),a.number(2));
        c.add("‹ К заданию","job",a.campaign(),a.arg(1));
        c.show(escape(message));
    }

    private void confirm(BrandChat c, JsonNode v, Action a) {
        JsonNode j = item(v,"jobs",a.arg(1));
        String p = PLATFORMS.get(a.number(2));
        var link = list(j,"links").stream().filter(it -> p.equals(str(it,"platform"))).findFirst().orElse(null);
        if (!choosing(j) || link==null || !payable(link)) {
            job(c,v,j);
            return;
        }
        JsonNode quote = c.act(a,"quote",Map.of("jobId",id(j),"platform",p));
        if ("PENDING".equals(str(quote,"state"))) {
            refreshQuote(c,a,"Замер выполняется. Обновите расчёт");
            return;
        }
        boolean unavailable = quote.path("unavailable").asBoolean();
        if (!quote.hasNonNull("quoteId") || !quote.hasNonNull("capturedAt")
                || !unavailable && (!quote.hasNonNull("views") || !quote.hasNonNull("amount")))
            throw new IllegalArgumentException("Не получили расчёт. Откройте задание и обновите данные.");
        String text = "<b>" + label(p) + " · " + e(j,"title") + "</b>\n" + e(link,"url") + "\n"
                + money(j,"rate") + " за 1 000 · до " + money(j,"cap")
                + "\nСнимок на " + PROOF_TIME.format(Instant.parse(str(quote,"capturedAt"))) + " МСК"
                + (unavailable ? "\nИсточник недоступен. После подтверждения сохраним время запроса и резерв."
                    + " Для сверки подойдёт только первичный архив для этого ID и времени до секунды."
                    + " Без архива останется ручная проверка, без автоматического отказа или начисления."
                    : "\nПросмотров: " + e(quote,"views") + " · сумма до комиссии " + money(quote,"amount"))
                + (quote.hasNonNull("expiresAt") ? "\nПодтвердите до " + date(quote,"expiresAt") + " МСК." : "");
        if (!verified(link)) text += "\nПосле подтверждения сохраним замер. Заявка появится после сверки с исходником.";
        var prompt = c.ask(a);
        prompt.value = str(quote,"quoteId");
        c.add(!verified(link) ? "Подтвердить замер" : unavailable ? "Подтвердить и приложить запись" : "Зафиксировать и подать","pay",id(v),id(j),a.number(2),prompt.batchId);
        c.add("‹ К заданию","job",id(v),id(j));
        c.show(text + "\n\nПроверьте, что добавлены все размещения. Изменить выбор или добавить ссылки после подачи нельзя.");
    }
}
