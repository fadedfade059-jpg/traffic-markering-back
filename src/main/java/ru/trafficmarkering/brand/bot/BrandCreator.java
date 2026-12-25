package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.service.social.SocialAccountService;
import ru.trafficmarkering.service.social.SocialIntegration;
import ru.trafficmarkering.service.social.SocialVerificationService;

import java.time.Instant;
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

    void handle(BrandChat c, Action a, JsonNode input) {
        String text = str(input == null ? c.json.nullNode() : input, "text").strip();
        switch (a.op()) {
            case "offer" -> catalog(c,c.view(a),a.number(1));
            case "char" -> character(c,c.view(a),a.arg(1));
            case "profiles" -> profiles(c,c.view(a),a);
            case "connect" -> connect(c,a,text);
            case "verify" -> {
                var state = c.require("verify");
                if (!a.equals(state.action)) throw new IllegalArgumentException(INVALID);
                var account = verification.confirm(slug(a.number(2)),state.value);
                bind(c,a,a.arg(1),account.id().toString());
            }
            case "bind" -> {
                var state = c.require("profiles");
                if (!a.campaign().equals(state.action.campaign())) throw new IllegalArgumentException(INVALID);
                bind(c,a,state.action.arg(1),a.arg(1));
            }
            case "unhook" -> {
                var v = c.view(a);
                var p = item(v,"profiles",a.arg(1));
                c.add("Архивировать","remove",id(v),id(p));
                c.add("Отмена","char",id(v),str(p,"characterId"));
                c.show("Перенести аккаунт " + e(p,"username") + " в архив этого оффера? История и сроки выданных работ сохранятся. Для другого профиля бренда понадобится отдельный аккаунт в соцсети.");
            }
            case "remove" -> catalog(c,c.act(a,"archive",Map.of("profileId",a.arg(1))),0);
            case "plan" -> plan(c,c.view(a),a);
            case "options","more" -> options(c,c.view(a),a);
            case "book" -> {
                var state = c.require("options");
                if (!state.action.campaign().equals(a.campaign()) || state.action.number(2)!=a.number(2))
                    throw new IllegalArgumentException(INVALID);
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
                String p = PLATFORMS.get(a.number(2));
                if (input == null) {
                    c.ask(a);
                    c.add("‹ Задание","job",a.campaign(),a.arg(1));
                    c.show("Пришлите ссылку на вашу публикацию в " + label(p)
                            + ". Проверим аккаунт и время выхода. После подтверждения можно будет выбрать одну ссылку для оплаты.");
                } else {
                    if (!text.startsWith("https://")) throw new IllegalArgumentException("Отправьте одну ссылку на опубликованное видео.");
                    var v = c.act(a,"publish",Map.of("jobId",a.arg(1),"platform",p,"url",text));
                    job(c,v,item(v,"jobs",a.arg(1)));
                }
            }
            case "check" -> confirm(c,c.view(a),a);
            case "proof" -> {
                if (input == null) {
                    c.ask(a);
                    c.add("Отмена","job",a.campaign(),a.arg(1));
                    c.show("Пришлите запись экрана со статистикой на момент подачи. В подписи к видео укажите число просмотров цифрами, например <code>12345</code>. Для больших файлов используйте сайт.");
                } else {
                    String views = str(input,"caption").replaceAll("\\s+","");
                    if (!views.matches("[0-9]{1,12}") || Long.parseLong(views)>100000000000L)
                        throw new IllegalArgumentException("Отправьте запись экрана и укажите число просмотров в подписи к видео.");
                    var current = item(c.view(a),"jobs",a.arg(1));
                    if (!"REVIEW".equals(str(current,"status"))) throw new IllegalArgumentException(INVALID);
                    String recording = files.recording(BrandFiles.media(input,false));
                    var v = c.act(a,"pay",Map.of("jobId",a.arg(1),"platform",str(current,"selectedPlatform"),
                            "claimedViews",Long.parseLong(views),"recordingKey",recording));
                    job(c,v,item(v,"jobs",a.arg(1)));
                }
            }
            case "pay" -> {
                var v = c.act(a,"pay",Map.of("jobId",a.arg(1),"platform",PLATFORMS.get(a.number(2))));
                job(c,v,item(v,"jobs",a.arg(1)));
            }
            default -> throw new IllegalArgumentException(INVALID);
        }
    }

    private static String limits(JsonNode v) {
        return "Без подтверждённой ссылки: " + e(v,"pending") + " из 3. После первой проверки место освобождается."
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
        if (bound) c.add("Выбрать ролик","plan",id(v),charId,0);
        c.add("‹ Профили и контент","offer",id(v));
        c.show(text);
    }

    private void profiles(BrandChat c, JsonNode v, Action a) {
        var cid = id(v);
        c.ask(a);
        for (var it : c.page(list(v,"accounts"),a.number(2),n -> btn("Страница " + (n+1),"profiles",cid,a.arg(1),n))) {
            if (PLATFORMS.contains(str(it,"platform")))
                c.add(label(str(it,"platform")) + " · " + str(it,"username"),"bind",cid,id(it));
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
            c.ask(new Action("verify",a.args())).value = text;
            c.add("Проверить и привязать","verify",a.campaign(),a.arg(1),a.number(2));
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
        c.ask(new Action("options",a.args()));
        String text = "<b>" + e(it,"name") + "</b> · " + String.join(", ", platforms.stream().map(BrandChat::label).toList())
                + "\n" + money(it,"rate") + " за 1 000 · максимум " + money(cfg,"cap") + " за ролик"
                + (cfg.path("minViews").asLong()>0 ? "\nМинимум просмотров: " + e(cfg,"minViews") : "")
                + (cfg.path("maxViews").asLong()>0 ? "\nОплатим до " + e(cfg,"maxViews") + " просмотров" : "")
                + (cfg.path("awarded").asBoolean() ? "\nБонус за серию уже начислен."
                    : cfg.path("bonus").asLong()>0 ? "\nБонус " + money(cfg,"bonus") + " за " + e(cfg,"goal")
                    + " одобренных работ. Одобрено: " + cfg.path("approved").asInt() : "")
                + "\n24 часа на публикацию и отправку ссылок. Срок расчёта от " + e(cfg,"delay") + " до 168 часов после выхода."
                + "\n\n" + escape(shortText(str(it,"instructions"),1800)) + "\n\n" + limits(v);
        int n = 0;
        for (var video : videos) {
            c.url("Превью " + (++n) + " · " + shortText(str(video,"title"),40),str(video,"previewUrl"));
            c.add("Взять ролик " + n + " · " + str(video,"title"),"book",id(v),id(video),a.number(2));
        }
        if (videos.stream().anyMatch(video->str(video,"previewUrl").isBlank()))
            c.add("Обновить превью","more",id(v),a.arg(1),a.number(2),offset);
        if (choices.path("hasMore").asBoolean()) c.add("Ещё варианты","more",id(v),a.arg(1),a.number(2),offset+3);
        if (offset>0) c.add("В начало списка","options",id(v),a.arg(1),a.number(2));
        c.add("‹ Площадки","plan",id(v),a.arg(1),a.number(2));
        c.show(text + (videos.isEmpty() ? "\n\nДля выбранных площадок пока нет доступных видео." : ""));
    }

    private static String status(JsonNode it) {
        return switch(str(it,"status")) {
            case "RESERVED" -> "Нужна ссылка";
            case "INSPECTION" -> "Проверка публикации";
            case "PUBLISHED" -> "Выбрать ссылку";
            case "SUBMITTED" -> "На модерации";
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
        String cid = id(v), jid = id(job);
        boolean open = Set.of("RESERVED","PUBLISHED").contains(str(job,"status"));
        boolean inspecting = "INSPECTION".equals(str(job,"status"));
        var character = list(v,"characters").stream().filter(it -> id(it).equals(str(job,"characterId"))).findFirst();
        String text = "<b>" + e(job,"title") + "</b>\n" + status(job)
                + " · " + money(job,"rate") + " за 1 000 · до " + money(job,"cap") + "\n"
                + (job.hasNonNull("selectedPlatform") ? "\nВыбрано: " + label(str(job,"selectedPlatform")) : "")
                + (job.hasNonNull("views") ? " · " + e(job,"views") + " просмотров" : "")
                + ("APPROVED".equals(str(job,"status")) ? "\nНачислено: " + money(job,"earned")
                    + (job.path("bonusPaid").asLong()>0 ? " · бонус " + money(job,"bonusPaid") : "") : "");
        if (inspecting)
            text += "\n\nНе удалось автоматически проверить публикацию. Если вы разместили ролик в срок, прикрепите ссылку для проверки.";
        if (open) {
            c.url("Скачать исходник",str(job,"downloadUrl"));
            text += "\nВремя московское. Ссылки принимаем до " + date(job,"expiresAt")
                    + "\n" + character.map(it -> escape(shortText(str(it,"instructions"),1000))).orElse("")
                    + "\n\nПрикрепите все размещения. После этого выберите одну ссылку для оплаты до конца 7-х суток. Без подачи оплаты не будет.";
        }
        if ("REVIEW".equals(str(job,"status"))) {
            text += "\n\nНе удалось получить статистику автоматически. Срок подачи сохранён. Приложите запись экрана со счётчиком просмотров на момент подачи.";
            c.add("Приложить запись экрана","proof",cid,jid);
        }
        List<String> remaining = new ArrayList<>(strings(job,"platforms"));
        for (var link : list(job,"links")) {
            String p = str(link,"platform");
            remaining.remove(p);
            c.url("Открыть публикацию · " + label(p),str(link,"url"));
            text += "\n\n<b>" + label(p) + "</b> · выход " + date(link,"publishedAt") + " МСК"
                    + "\nПодача с " + date(link,"opensAt") + " до " + date(link,"deadline") + " МСК"
                    + (link.hasNonNull("views") ? "\nПредварительно: " + e(link,"views") + " просмотров" : "");
            if (open && payable(link)) c.add("Выбрать для оплаты · " + label(p),"check",cid,jid,PLATFORMS.indexOf(p));
        }
        if (inspecting || open && Instant.now().isBefore(Instant.parse(str(job,"expiresAt"))))
            for (String p : remaining) c.add("Я опубликовал · " + label(p),"post",cid,jid,PLATFORMS.indexOf(p));
        c.add("Обновить","job",cid,jid);
        c.add("‹ Мои задания","jobs",cid);
        c.menu();
        c.show(text);
    }

    private static boolean payable(JsonNode link) {
        Instant now = Instant.now();
        return !now.isBefore(Instant.parse(str(link,"opensAt"))) && now.isBefore(Instant.parse(str(link,"deadline")));
    }

    private void confirm(BrandChat c, JsonNode v, Action a) {
        JsonNode j = item(v,"jobs",a.arg(1));
        String p = PLATFORMS.get(a.number(2));
        var link = list(j,"links").stream().filter(it -> p.equals(str(it,"platform"))).findFirst().orElseThrow();
        if (!"PUBLISHED".equals(str(j,"status")) || !payable(link)) {
            job(c,v,j);
            return;
        }
        String text = "<b>" + label(p) + " · " + e(j,"title") + "</b>\n" + e(link,"url") + "\n"
                + money(j,"rate") + " за 1 000 · до " + money(j,"cap");
        if (link.hasNonNull("views")) {
            long views = link.path("views").asLong();
            long billable = views < j.path("minViews").asLong() ? 0 : Math.min(views,j.path("maxViews").asLong(Long.MAX_VALUE));
            var amount = java.math.BigDecimal.valueOf(billable).multiply(java.math.BigDecimal.valueOf(j.path("rate").asLong()))
                    .movePointLeft(3).min(java.math.BigDecimal.valueOf(j.path("cap").asLong())).setScale(0,java.math.RoundingMode.DOWN);
            text += "\nПредварительно: " + views + " просмотров, $" + amount.movePointLeft(2).toPlainString();
        }
        c.add("Зафиксировать и подать","pay",id(v),id(j),a.number(2));
        c.add("‹ К заданию","job",id(v),id(j));
        c.show(text + "\n\nПроверьте, что добавлены все размещения. Запросим актуальные просмотры только этой публикации. Изменить выбор или добавить ссылки после подачи нельзя.");
    }
}
