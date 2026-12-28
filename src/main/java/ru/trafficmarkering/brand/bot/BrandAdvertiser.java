package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.dto.campaign.*;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.*;
import ru.trafficmarkering.service.campaign.CampaignService;
import ru.trafficmarkering.service.campaign.CampaignTopicService;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static ru.trafficmarkering.brand.bot.BrandChat.*;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;

@Component
@RequiredArgsConstructor
final class BrandAdvertiser {
    private final BrandFiles files;
    private final CampaignService campaigns;
    private final CampaignTopicService topics;

    void handle(BrandChat c, Action a, JsonNode input) {
        String text = input == null ? "" : str(input,"text").strip();
        switch (a.op()) {
            case "anew" -> {
                if (input == null) {
                    c.ask(a);
                    c.menu();
                    c.show("<b>Новый оффер · Бренд-аккаунты</b>\n\nПришлите название первой строкой, ниже — описание оффера. Создадим черновик без списаний. Профили и контент можно добавить позже.");
                } else {
                    String[] fields = text.split("\\R",2);
                    if (fields.length!=2 || fields[0].isBlank() || fields[0].length()>255 || fields[1].isBlank())
                        throw new IllegalArgumentException("Напишите название и описание на отдельных строках.");
                    var dto = campaigns.create(CampaignCreateUpdateRequestDTO.builder()
                            .title(fields[0]).description(fields[1]).brandAccounts(true)
                            .platforms(Platform.acceptingVideos()).paymentModel(PaymentModel.CONTINUOUS).build());
                    open(c,dto.id());
                }
            }
            case "aoffer" -> offer(c,c.view(a),a.number(1));
            case "aedit" -> edit(c,a,input,text);
            case "asave" -> {
                var state = c.require("aedit");
                if (state.value==null || a.number(2)!=state.batchId || !a.args().subList(0,2).equals(state.action.args())) throw new IllegalArgumentException(INVALID);
                var request = copy(owned(c,a));
                request.setBudgetKopecks(cents(state.value));
                campaigns.update(a.campaign(),request);
                open(c,a.campaign());
            }
            case "astatus" -> {
                owned(c,a);
                campaigns.updateStatus(a.campaign(),new CampaignStatusUpdateRequestDTO(
                        a.number(1)==1 ? CampaignStatus.ACTIVE : CampaignStatus.PAUSED));
                open(c,a.campaign());
            }
            case "asets" -> {
                if (input == null) {
                    c.ask(a);
                    c.add("Отмена","aoffer",a.campaign());
                    c.show("Пришлите через пробел максимум выплаты за ролик в $, ожидание до подачи в часах (0–167), бонус в $ и число одобрений для него.\n\nПример без бонуса: <code>25 24 0 0</code>.");
                } else {
                    String[] vals = text.split("\\s+");
                    if (vals.length!=4) throw new IllegalArgumentException("Нужно четыре числа.");
                    offer(c,c.act(a,"settings",Map.of("cap",cents(vals[0]),"delay",vals[1],"bonus",cents(vals[2]),"goal",vals[3])),0);
                }
            }
            case "acancel" -> {
                if (c.require("abatch").batchId!=a.number(2)) throw new IllegalArgumentException(INVALID);
                files.cancel(c,a);
                character(c,c.view(a),a.arg(1),0);
            }
            case "achar" -> character(c,c.view(a),a.arg(1),a.number(2));
            case "afield" -> field(c,a,input,text);
            case "atog","aprev","aseal" -> {
                var state = c.require("achar");
                if (!state.action.campaign().equals(a.campaign()) || state.batchId!=a.number(3))
                    throw new IllegalArgumentException(INVALID);
                if (a.op().equals("atog")) c.act(a,"toggle",Map.of("videoId",a.arg(1),"enabled",a.number(2)==1));
                else c.act(a,a.op().equals("aseal")?"seal":"retryPreview",Map.of("videoId",a.arg(1)));
                character(c,c.view(a),state.action.arg(1),state.action.number(2));
            }
            case "ahide" -> character(c,c.act(a,"character",Map.of("id",a.arg(1),"enabled",a.number(2)==1)),a.arg(1),0);
            case "abatch","areview","asend" -> files.batch(c,a,input);
            case "apick" -> files.pickProfile(c,a);
            case "aqueue","aretry","areport","adraft" -> files.history(c,a);
            case "astats" -> stats(c,a);
            default -> throw new IllegalArgumentException(INVALID);
        }
    }

    private void open(BrandChat c,UUID id) {
        offer(c,c.view(new Action("aoffer",List.of(id.toString()))),0);
    }

    private void offer(BrandChat c,JsonNode v,int page) {
        var cfg = v.path("config");
        String id = id(v);
        var dto = campaigns.getById(UUID.fromString(id));
        for (var it : c.page(list(v,"characters"),page,n -> btn("Страница " + (n+1),"aoffer",id,n)))
            c.add(str(it,"name") + (it.path("enabled").asBoolean() ? "" : " · скрыт") + " · " + money(it,"rate"),"achar",id,id(it));
        c.add("＋ Добавить профиль","afield",id);
        if (!v.path("characters").isEmpty()) c.add("Загрузить контент","apick",id);
        c.rows.add(List.of(btn("Ставка","aedit",id,1),btn("Бюджет","aedit",id,2)));
        c.rows.add(List.of(btn("Обложка","aedit",id,3),btn("Тематика","aedit",id,4)));
        c.rows.add(List.of(btn("Площадки","aedit",id,5),btn("Описание","aedit",id,6)));
        c.add("Лимит, срок и бонус","asets",id);
        c.add("Статистика","astats",id,7);
        boolean live = "ACTIVE".equals(dto.status());
        if (!"COMPLETED".equals(dto.status())) c.add(live ? "Поставить на паузу" : "Запустить оффер","astatus",id,live ? 0 : 1);
        c.menu();
        c.show("<b>" + e(v,"title") + "</b> · " + escape(dto.statusDescription())
                + "\nТематика: " + escape(Objects.toString(dto.topicDescription(),"—")) + " · обложка " + (dto.photoKey()==null?"не загружена":"загружена")
                + "\nПлощадки: " + String.join(", ",strings(v,"platforms").stream().map(BrandChat::label).toList())
                + "\n\nБюджет " + money(cfg,"budget") + " · свободно " + money(cfg,"free")
                + "\nВ резерве " + money(cfg,"reserved") + " · начислено " + money(cfg,"spent")
                + "\n\nСтавка " + money(cfg,"rate") + " за 1 000 · максимум " + money(cfg,"cap")
                + "\nПодача через " + e(cfg,"delay") + " ч." + (cfg.path("bonus").asLong()>0 ? " Бонус " + money(cfg,"bonus") + " за " + e(cfg,"goal") + " работ." : "")
                + "\n\n<b>Профили и контент</b>\n"
                + (v.path("characters").isEmpty() ? "Профилей пока нет. Оффер можно запустить без контента. Добавьте профиль сейчас или позже."
                    : (v.path("videos").isEmpty() ? "Контента пока нет. Креаторы увидят пустой каталог. Оффер можно запустить без роликов. " : "")
                    + "Нажмите «Загрузить контент» и выберите профиль для каждой партии."));
    }

    private CampaignDTO owned(BrandChat c, Action a) {
        var dto = campaigns.getById(a.campaign());
        if (!dto.brandAccounts() || !c.owner.getId().equals(dto.customerId())) throw new IllegalArgumentException(INVALID);
        return dto;
    }

    private void edit(BrandChat c,Action a,JsonNode input,String text) {
        int field = a.number(1);
        if (input == null) {
            String prompt = switch (field) {
                case 1 -> "Укажите ставку за 1 000 просмотров в долларах.";
                case 2 -> "Укажите новый общий бюджет оффера в долларах. Затем подтвердите изменение.";
                case 3 -> "Пришлите обложку в JPG, PNG или WebP.";
                case 4 -> "Отправьте код тематики:\n" + topics.getPopular().stream().limit(20)
                        .map(t -> "<code>" + escape(t.code()) + "</code> · " + escape(t.description())).collect(Collectors.joining("\n"));
                case 5 -> "Пришлите номера площадок подряд. 1 — TikTok, 2 — Reels, 3 — Shorts. Например, 13.";
                default -> "Пришлите новое описание оффера.";
            };
            c.ask(a);
            c.add("Отмена","aoffer",a.campaign());
            c.show(prompt);
            return;
        }
        var dto = owned(c,a);
        var request = copy(dto);
        switch (field) {
            case 1 -> {
                long rate = cents(text);
                if (rate==0) throw new IllegalArgumentException("Ставка должна быть больше нуля.");
                request.setRatePerThousandKopecks(rate);
            }
            case 2 -> {
                long value = cents(text);
                var pending = c.ask(a);
                pending.value = text;
                c.add("Подтвердить бюджет","asave",a.campaign(),field,pending.batchId);
                c.add("Отмена","aoffer",a.campaign());
                c.show("Новый общий бюджет — $" + BigDecimal.valueOf(value,2) + ". Разницу спишем из кошелька Offer или вернём в него.");
                return;
            }
            case 3 -> request.setPhotoKey(files.upload(c,a,BrandFiles.media(input,true),true));
            case 4 -> request.setTopic(text);
            case 5 -> {
                if (!text.matches("[123]{1,3}")) throw new IllegalArgumentException("Используйте цифры от 1 до 3.");
                request.setPlatforms(text.chars().mapToObj(ch -> Platform.valueOf(PLATFORMS.get(ch-'1'))).collect(Collectors.toSet()));
            }
            default -> {
                if (text.isBlank()) throw new IllegalArgumentException("Нужно текстовое описание.");
                request.setDescription(text);
            }
        }
        campaigns.update(a.campaign(),request);
        open(c,a.campaign());
    }

    // CampaignService.update заменяет поля целиком. Сохраняем также данные, добавленные с сайта.
    static CampaignCreateUpdateRequestDTO copy(CampaignDTO d) {
        return CampaignCreateUpdateRequestDTO.builder().brandAccounts(true).title(d.title()).description(d.description())
                .photoKey(d.photoKey()).topic(d.topic()).ratePerThousandKopecks(d.ratePerThousandKopecks())
                .budgetKopecks(d.budgetKopecks()).platforms(d.platforms().stream().map(Platform::valueOf).collect(Collectors.toSet()))
                .viewRegion(d.viewRegion()==null ? null : ViewRegion.valueOf(d.viewRegion()))
                .minVideoSeconds(d.minVideoSeconds()).minPaidViews(d.minPaidViews()).maxPaidViews(d.maxPaidViews())
                .startsAt(d.startsAt()==null ? null : Instant.parse(d.startsAt())).endsAt(d.endsAt()==null ? null : Instant.parse(d.endsAt()))
                .paymentModel(PaymentModel.CONTINUOUS)
                .materials(d.materials().stream().map(m -> CampaignMaterialRequestDTO.builder().title(m.title())
                        .kind(MaterialKind.valueOf(m.kind())).fileKey(m.fileKey()).contentType(m.contentType())
                        .sizeBytes(m.sizeBytes()).url("LINK".equals(m.kind()) ? m.url() : null).build()).toList()).build();
    }

    static long cents(String text) {
        if (!text.matches("\\d{1,9}([,.]\\d{1,2})?")) throw new IllegalArgumentException("Укажите сумму в долларах, например 3.50.");
        return new BigDecimal(text.replace(',','.')).movePointRight(2).longValueExact();
    }

    private void character(BrandChat c,JsonNode v,String ch,int page) {
        character(c,v,ch,page,false);
    }

    private void character(BrandChat c,JsonNode v,String ch,int page,boolean created) {
        String cid = id(v);
        var it = item(v,"characters",ch);
        c.add("＋ Загрузить контент","abatch",cid,ch);
        if (created) c.add("Загрузить позже","aoffer",cid);
        c.rows.add(List.of(btn("Название","afield",cid,ch,0),btn("Аватар","afield",cid,ch,1),btn("Ставка","afield",cid,ch,2)));
        c.rows.add(List.of(btn("Описание","afield",cid,ch,3),btn("Условия","afield",cid,ch,4),btn("Примеры","afield",cid,ch,5)));
        boolean enabled = it.path("enabled").asBoolean();
        c.add(enabled ? "Скрыть профиль" : "Показать профиль","ahide",cid,ch,enabled ? 0 : 1);
        int offset = Math.max(0,page)*PAGE;
        var state = c.ask(new Action("achar",List.of(cid,ch,Integer.toString(page))));
        var lib = c.act(state.action,"library",Map.of("characterId",ch,"offset",offset));
        var videos = list(lib,"videos");
        if (page>0) c.add("‹ Страница " + page,"achar",cid,ch,page-1);
        StringBuilder library = new StringBuilder();
        if (videos.isEmpty()) library.append(page==0 ? "\n\nРоликов пока нет." : "\n\nКонец списка.");
        for (var m : videos.stream().limit(PAGE).toList()) {
            boolean on = m.path("enabled").asBoolean();
            String number = Integer.toString(++offset);
            String title = number + ". " + shortText(str(m,"title"),36);
            library.append("\n").append(escape(title)).append(" · выдач ").append(e(m,"uses"));
            if (m.path("needsSeal").asBoolean()) {
                library.append(" · нужна сверка файла");
                c.add("Сверить и защитить " + number,"aseal",cid,id(m),0,state.batchId);
                continue;
            }
            c.url(title,str(m,"previewUrl"));
            if ("FAILED".equals(str(m,"previewStatus"))) {
                library.append(" · превью недоступно");
                if (on && m.path("canRetryPreview").asBoolean(true))
                    c.add("Повторить превью " + number,"aprev",cid,id(m),0,state.batchId);
            }
            c.add((on ? "Снять с выдачи " : "Вернуть в выдачу ") + number,"atog",cid,id(m),on ? 0 : 1,state.batchId);
        }
        if (videos.size()>PAGE || lib.path("hasMore").asBoolean()) c.add("Страница " + (page+2) + " ›","achar",cid,ch,page+1);
        if (!created) c.add("‹ Оффер","aoffer",cid);
        c.show((created ? "Профиль сохранён. Контент можно загрузить позже из оффера.\n\n" : "")
                + "Профиль бренда · <b>" + e(it,"name") + "</b> · " + money(it,"rate") + " за 1 000"
                + "\nВыбрали " + e(it,"chosen") + " · активны за 7 дней " + e(it,"active")
                + (it.path("legacyAvatarCount").asInt()>0?"\nЗагрузите старые аватары повторно. До проверки они скрыты.":"")
                + "\nАватаров: " + it.path("avatars").size() + "\n\n"
                + escape(shortText(str(it,"bio"),600)) + "\n" + escape(shortText(str(it,"instructions"),1000))
                + "\n" + escape(shortText(str(it,"examples"),600)) + library);
    }

    private void field(BrandChat c,Action a,JsonNode input,String text) {
        boolean create = a.args().size()==1;
        int n = a.number(2);
        if (input == null) {
            c.ask(a);
            if (create) c.add("Отмена","aoffer",a.campaign());
            else c.add("Отмена","achar",a.campaign(),a.arg(1));
            c.show(List.of("Как назвать профиль? Подойдёт название бренда, продукта, игры или имя персонажа.",
                    "Пришлите аватар в JPG, PNG или WebP. Для одного профиля можно добавить до 12 вариантов.",
                    "Ставка за 1 000 в долларах. Отправьте 0 для общей ставки.","Расскажите, чему посвящён профиль и как креатору оформить аккаунт в соцсети.",
                    "Пришлите условия, рекламную ссылку, подпись, требования к маркировке и правкам.",
                    "Пришлите варианты названия и описания аккаунта, а также ссылки на примеры публикаций.").get(n));
            return;
        }
        Map<String,Object> fields = new HashMap<>();
        if (!create) fields.put("id",a.arg(1));
        else fields.put("requestId",c.require("afield").requestId.toString());
        if (n==1) {
            var keys = new ArrayList<>(strings(item(c.view(a),"characters",a.arg(1)),"avatarKeys"));
            if (keys.size()>=12) throw new IllegalArgumentException("У этого профиля уже 12 аватаров.");
            keys.add(files.upload(c,a,BrandFiles.media(input,true),false));
            fields.put("avatarKeys",keys);
        } else if (n==2) fields.put("rate",text.equals("0") ? null : cents(text));
        else {
            if (text.isBlank()) throw new IllegalArgumentException("Нужно текстовое сообщение.");
            fields.put(List.of("name","","","bio","instructions","examples").get(n),text);
        }
        var v = c.act(a,"character",fields);
        String id = create ? id(list(v,"characters").stream().filter(m -> fields.get("requestId").equals(str(m,"requestId")))
                .findFirst().orElseThrow(() -> new IllegalArgumentException(INVALID))) : a.arg(1);
        character(c,v,id,0,create);
    }

    private void stats(BrandChat c,Action a) {
        var v = c.view(a);
        int days = a.number(1);
        String cid = id(v);
        var stats = c.act(a,"stats",Map.of("days",days));
        String text = "<b>Статистика · " + (days==0 ? "всё время" : days + " дней") + "</b>\n"
                + "Публикации по дате выхода, начисления по дате одобрения. Клики — нет данных.\n";
        c.rows.add(List.of(btn("7 дней","astats",cid,7),btn("30 дней","astats",cid,30),btn("Всё время","astats",cid,0)));
        for (var row : c.page(list(stats,"stats"),a.number(2),n -> btn("Страница " + (n+1),"astats",cid,days,n))) {
            var ch = item(v,"characters",str(row,"characterId"));
            text += "\n<b>" + escape(shortText(str(ch,"name"),55)) + "</b> · креаторов " + e(row,"creators")
                    + "\nПубликаций " + e(row,"posts") + " · замеров " + row.path("measured").asText("—")
                    + " · просмотров " + (row.hasNonNull("views") ? e(row,"views") : "нет данных")
                    + "\nСреднее " + (row.path("posts").asLong()==0 || !row.hasNonNull("average") ? "—" : e(row,"average"))
                    + "\nОдобрено " + row.path("approved").asText("—") + " · на проверке " + row.path("review").asText("—")
                    + " · фрод " + row.path("fraud").asText("—")
                    + "\nПросмотры одобренных работ до лимита " + row.path("approvedViews").asText("нет данных")
                    + "\nНачислено " + money(row,"accrued") + " · в том числе бонус " + money(row,"seriesBonus")
                    + "\nЗачислено " + money(row,"credited") + "\n";
            for (var leader : list(row,"leaders").stream().limit(3).toList())
                text += "• " + escape(shortText(str(leader,"name"),40)) + " · " + (leader.hasNonNull("views") ? e(leader,"views") + " просмотров" : "нет данных") + "\n";
        }
        c.add("‹ Оффер","aoffer",cid);
        c.show(text);
    }
}
