package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ru.trafficmarkering.brand.BrandService;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static ru.trafficmarkering.service.studio.telegram.TelegramClient.*;

/** Состояние одного запроса. Для кнопок и загрузки храним только временный ввод, данные оффера читаем заново. */
final class BrandChat {
    static final List<String> PLATFORMS = List.of("TIKTOK", "INSTAGRAM", "YOUTUBE_SHORTS");
    static final String INVALID = "Карточка устарела. Откройте /brands ещё раз.";
    static final int PAGE = 6;
    static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Moscow"));

    record Action(String op, List<String> args) {
        String arg(int n) { return args.get(n); }
        UUID campaign() { return UUID.fromString(arg(0)); }
        int number(int n) { return args.size() > n ? Integer.parseInt(arg(n)) : 0; }

        static Action parse(String data) {
            var fields = data.substring(BrandBot.PREFIX.length()).split(":");
            List<String> args = new ArrayList<>();
            for (int i = 1; i < fields.length; i++) {
                String s = fields[i];
                if (s.length() == 22) {
                    var bytes = ByteBuffer.wrap(Base64.getUrlDecoder().decode(s));
                    s = new UUID(bytes.getLong(), bytes.getLong()).toString();
                }
                args.add(s);
            }
            return new Action(fields[0], args);
        }
    }

    /** Callback data в Telegram ограничено 64 байтами. Два UUID в base64url занимают 44. */
    static String data(String op, Object... args) {
        var result = new StringBuilder(BrandBot.PREFIX).append(op);
        for (Object arg : args) {
            String s = String.valueOf(arg);
            if (s.length() == 36) {
                UUID id = UUID.fromString(s);
                s = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(16)
                        .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array());
            }
            result.append(':').append(s);
        }
        if (result.length() > 64) throw new IllegalStateException("Длинная кнопка Telegram");
        return result.toString();
    }

    static class Prompt {
        final Action action;
        final Long messageId;
        BrandBatchQueue.Draft draft;
        List<BrandFiles.Media> files() { return draft==null ? List.of() : draft.files(); }
        // Отличаем старое подтверждение от новой партии для того же профиля и с тем же числом файлов.
        List<String> allowedPlatforms = List.of();
        int batchId = java.util.concurrent.ThreadLocalRandom.current().nextInt(100000,1000000);
        UUID requestId = UUID.randomUUID();
        String value;
        boolean submitted;
        boolean acceptsInput() {
            return switch (action.op()) {
                case "anew","aedit","asets","afield","abatch","post","proof","connect" -> true;
                default -> false;
            };
        }
        Prompt(Action action, Long messageId) {
            this.action = action;
            this.messageId = messageId;
        }
    }

    final User owner;
    final TelegramClient client;
    final long chat;
    final Long messageId;
    final ObjectMapper json;
    final BrandService service;
    final Prompt previous;
    Prompt next;
    final List<List<Map<String,Object>>> rows = new ArrayList<>();

    BrandChat(User owner, TelegramClient client, long chat, Long messageId, ObjectMapper json, BrandService service, Prompt previous) {
        this.owner = owner;
        this.client = client;
        this.chat = chat;
        this.messageId = messageId;
        this.json = json;
        this.service = service;
        this.previous = previous;
    }

    Prompt ask(Action action) {
        next = new Prompt(action, messageId);
        return next;
    }

    Prompt require(String op) {
        if (previous == null || !op.equals(previous.action.op()) || !Objects.equals(previous.messageId, messageId))
            throw new IllegalArgumentException(INVALID);
        return previous;
    }

    JsonNode view(Action action) {
        return json.valueToTree(service.view(owner.getId(), action.campaign()));
    }

    JsonNode act(Action action, String op, Map<String,Object> args) {
        return json.valueToTree(service.action(owner.getId(), action.campaign(), op, args));
    }

    static String str(JsonNode n, String key) { return n.path(key).asText(""); }
    static String id(JsonNode n) { return str(n, "id"); }
    static String e(JsonNode n, String key) { return escape(str(n, key)); }
    static List<JsonNode> list(JsonNode n, String key) {
        List<JsonNode> result = new ArrayList<>();
        n.path(key).forEach(result::add);
        return result;
    }
    static List<String> strings(JsonNode n, String key) { return list(n, key).stream().map(JsonNode::asText).toList(); }
    static JsonNode item(JsonNode n, String key, String id) {
        return list(n,key).stream().filter(it -> id(it).equals(id)).findFirst().orElseThrow(() -> new IllegalArgumentException(INVALID));
    }
    static String money(JsonNode n, String key) {
        return n.hasNonNull(key) ? "$" + BigDecimal.valueOf(n.path(key).asLong(), 2).toPlainString() : "—";
    }
    static String date(JsonNode n, String key) { return n.hasNonNull(key) ? DATE.format(Instant.parse(str(n,key))) : "—"; }
    static String label(String platform) {
        return switch (platform) {
            case "INSTAGRAM" -> "Reels";
            case "YOUTUBE_SHORTS" -> "Shorts";
            default -> "TikTok";
        };
    }
    static int bit(String platform) { return 1 << PLATFORMS.indexOf(platform); }
    static List<String> selected(int mask) { return PLATFORMS.stream().filter(p -> (mask & bit(p)) != 0).toList(); }
    static String shortText(String s, int max) {
        return s.codePointCount(0, s.length()) <= max ? s : s.substring(0, s.offsetByCodePoints(0, max - 1)) + "…";
    }
    static Map<String,Object> btn(String text, String op, Object... args) {
        return button(shortText(text, 60), data(op, args));
    }
    void add(String text, String op, Object... args) { rows.add(List.of(btn(text,op,args))); }
    void url(String text, String url) {
        if (url.startsWith("https://")) rows.add(List.of(urlButton(text,url)));
    }
    void menu() { add("‹ Бренд-аккаунты", "menu"); }
    void show(String html) {
        if (messageId == null) client.sendMessage(chat, html, keyboard(rows), null);
        else client.editMessage(chat, messageId, html, keyboard(rows));
    }

    List<JsonNode> page(List<JsonNode> all, int page, java.util.function.IntFunction<Map<String,Object>> nav) {
        int start = Math.min(Math.max(0,page), Math.max(0,(all.size()-1)/PAGE)) * PAGE;
        int end = Math.min(all.size(), start+PAGE);
        List<Map<String,Object>> paging = new ArrayList<>();
        if (start > 0) paging.add(nav.apply(start/PAGE-1));
        if (end < all.size()) paging.add(nav.apply(start/PAGE+1));
        if (!paging.isEmpty()) rows.add(paging);
        return all.subList(start, end);
    }
}
