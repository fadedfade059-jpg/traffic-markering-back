package ru.trafficmarkering.service.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Explicit test recipients only. The known Railway Development environment cannot opt out by omitting a profile. */
@Component
public final class DeliveryGuard {
    public static final String DEVELOPMENT = "6d64659b-33da-44e8-86ed-a81d9f9cfbb1";
    public enum Bot { STUDIO, MODERATION }
    public static final class Blocked extends IllegalStateException {
        public Blocked() { super("Отправка запрещена в тестовом режиме"); }
    }

    private final boolean restricted;
    private final boolean studioOnly;
    private final Clock clock;
    private final Instant started;
    private final Instant studioUntil;
    private final long studioChat;
    private volatile long activatedAt;
    private final Set<Long> chats;
    private final Set<String> emails;
    private final ConcurrentHashMap<String,Long> callbacks = new ConcurrentHashMap<>();
    private static final DeliveryGuard STANDARD = new DeliveryGuard(null);

    // For legacy non-Spring constructors. Spring always injects the environment-bound instance.
    public static DeliveryGuard standard() { return STANDARD; }

    @Autowired
    public DeliveryGuard(Environment env) {
        this(env, Clock.systemUTC());
    }

    DeliveryGuard(Environment env, Clock clock) {
        this.clock = clock;
        started = clock.instant();
        String mode = env != null ? env.getProperty("offer.delivery.studio-only","false") : "false";
        // An invalid explicit switch must not fall through to a shared allowlist or production.
        studioOnly = !"false".equalsIgnoreCase(mode);
        restricted = env != null && (studioOnly || env.acceptsProfiles(Profiles.of("offer-test"))
                || DEVELOPMENT.equalsIgnoreCase(env.getProperty("RAILWAY_ENVIRONMENT_ID"))
                || "development".equalsIgnoreCase(env.getProperty("RAILWAY_ENVIRONMENT_NAME")));
        chats = restricted && !studioOnly ? parseChats(env.getProperty("offer.delivery.test-chats","")) : Set.of();
        emails = restricted && !studioOnly ? parseEmails(env.getProperty("offer.delivery.test-emails","")) : Set.of();
        boolean development = "true".equalsIgnoreCase(mode) && DEVELOPMENT.equals(env.getProperty("RAILWAY_ENVIRONMENT_ID"));
        String chat = development ? env.getProperty("offer.delivery.studio-chat","") : "";
        studioChat = chat.matches("[1-9][0-9]{0,15}") ? Long.parseLong(chat) : 0;
        studioUntil = studioChat > 0 ? deadline(env.getProperty("offer.delivery.studio-until","")) : Instant.MIN;
    }

    private Instant deadline(String utc) {
        if (!utc.endsWith("Z")) return Instant.MIN;
        try {
            Instant end = Instant.parse(utc);
            return end.isAfter(started.plusSeconds(86400)) ? Instant.MIN : end;
        } catch (DateTimeParseException invalid) {
            return Instant.MIN;
        }
    }

    private static Set<Long> parseChats(String csv) {
        var ids = new HashSet<Long>();
        for (String value : csv.split(",",-1)) {
            String id = value.strip();
            if (!id.matches("[1-9][0-9]{0,15}")) return Set.of();
            ids.add(Long.parseLong(id));
        }
        return Set.copyOf(ids);
    }

    private static Set<String> parseEmails(String csv) {
        var addresses = new HashSet<String>();
        for (String value : csv.split(",",-1)) {
            String address = value.strip();
            if (address.length()>254 || !address.matches("[A-Za-z0-9._+%-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+"))
                return Set.of();
            addresses.add(address);
        }
        return Set.copyOf(addresses);
    }

    public boolean restricted() { return restricted; }
    public boolean studioOnly() { return studioOnly; }

    /** Startup may check Studio identity and the existing webhook before any private reply is allowed. */
    public boolean studioWindowOpen() {
        Instant now = clock.instant();
        return studioOnly && !now.isBefore(started) && now.isBefore(studioUntil);
    }

    public boolean studioActivated() { return activatedAt != 0 && studioWindowOpen(); }

    // Only the interactive Studio client can use this. Background queues keep the empty shared list.
    public boolean allowsStudioChat(long chat) {
        return studioOnly ? studioActivated() && studioChat == chat : allowsChat(chat);
    }

    private synchronized boolean acceptsStudio(Bot bot, long chat, JsonNode source, boolean callback) {
        if (bot != Bot.STUDIO || chat != studioChat || !studioWindowOpen()
                || source.path("from").path("is_bot").asBoolean()) return false;
        JsonNode date = (callback ? source.path("message") : source).path("date");
        if (!date.isIntegralNumber() || !date.canConvertToLong()) return false;
        long sent = date.longValue();
        long now = clock.instant().getEpochSecond();
        // Telegram message dates have one-second precision. Never replay a previous session on restart.
        if (sent <= started.getEpochSecond() || sent > now + 5 || sent < activatedAt) return false;
        if (activatedAt == 0) {
            if (callback || now - sent > 120 || !"/id".equals(source.path("text").asText())) return false;
            activatedAt = sent;
        }
        return true;
    }

    public Set<Long> chats() { return chats; }
    public boolean allowsChat(long chat) { return !restricted || chats.contains(chat); }
    public boolean allowsEmail(String to) { return !restricted || to != null && emails.contains(to); }
    public void requireChat(long chat) { if (!allowsChat(chat)) throw new Blocked(); }
    public void requireEmail(String to) { if (!allowsEmail(to)) throw new Blocked(); }

    // Only accept private, signed webhook updates with a matching sender. Callback answers have no chat_id.
    public boolean accepts(Bot bot,JsonNode update) {
        if (!restricted) return true;
        if (update == null || update.has("callback_query") == update.has("message")) return false;
        boolean callback = update.has("callback_query");
        JsonNode source = update.path(callback ? "callback_query" : "message");
        JsonNode chat = (callback ? source.path("message") : source).path("chat");
        JsonNode id = chat.path("id"), sender = source.path("from").path("id");
        if (!"private".equals(chat.path("type").asText()) || !id.isIntegralNumber() || !id.canConvertToLong()
                || !sender.isIntegralNumber() || !sender.canConvertToLong() || sender.longValue()!=id.longValue()
                || !(studioOnly ? acceptsStudio(bot,id.longValue(),source,callback) : allowsChat(id.longValue()))) return false;
        if (callback) {
            String key = source.path("id").asText("");
            long now = System.nanoTime();
            callbacks.values().removeIf(deadline -> deadline-now <= 0);
            if (key.isBlank() || key.length()>128 || callbacks.size()>=1024) return false;
            callbacks.put(bot.name()+":"+key,now+60_000_000_000L);
        }
        return true;
    }

    public void requireCallback(Bot bot,Object id) {
        if (!restricted) return;
        if (studioOnly && (bot != Bot.STUDIO || !studioActivated())) throw new Blocked();
        Long deadline = callbacks.remove(bot.name()+":"+id);
        if (deadline==null || deadline-System.nanoTime()<=0) throw new Blocked();
    }
}
