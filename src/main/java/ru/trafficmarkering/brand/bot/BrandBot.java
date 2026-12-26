package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.Striped;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.brand.BrandService;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Lock;

import static ru.trafficmarkering.brand.bot.BrandChat.*;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.*;

/** Раздел основного Offer-бота. Предварительно StudioBot находит владельца по действующей привязке Telegram. */
@Slf4j
@Component
@RequiredArgsConstructor
public class BrandBot {
    public static final String PREFIX = "ba:";
    private final TelegramClient client;
    private final ObjectMapper json;
    private final BrandService service;
    private final BrandCreator creator;
    private final BrandAdvertiser advertiser;

    private record Identity(long user, long chat) {}
    private final Cache<Identity,Prompt> prompts = CacheBuilder.newBuilder().maximumSize(4096)
            .expireAfterAccess(Duration.ofMinutes(30)).build();
    private final Striped<Lock> locks = Striped.lock(256);

    public static Map<String,Object> menuButton() { return btn("Бренд-аккаунты","menu"); }

    public boolean message(User owner, long chat, String command, String argument, JsonNode message) {
        var key = new Identity(owner.getId(), chat);
        if ("/brands".equals(command) || ("/start".equals(command) && "brands".equals(argument))) {
            handle(owner, key, null, new Action("menu",List.of()), null);
            return true;
        }
        if (!command.isEmpty()) {
            var lock = locks.get(key);
            lock.lock();
            try {
                var pending = prompts.getIfPresent(key);
                if (pending != null && pending.files().isEmpty()) prompts.invalidate(key);
            } finally {
                lock.unlock();
            }
            return false;
        }
        return handle(owner, key, null, null, message);
    }

    public void callback(User owner, JsonNode callback) {
        var message = callback.path("message");
        long chat = message.path("chat").path("id").asLong();
        String callbackId = str(callback,"id"), data = str(callback,"data");
        long messageId = message.path("message_id").asLong();
        if (chat <= 0 || messageId <= 0 || callback.path("from").path("id").asLong() != chat
                || !"private".equals(str(message.path("chat"), "type")) || !data.startsWith(PREFIX)
                || !message.path("reply_markup").findValuesAsText("callback_data").contains(data)) {
            client.answerCallback(callbackId, INVALID);
            return;
        }
        Action action;
        try {
            action = Action.parse(data);
        } catch (RuntimeException invalid) {
            client.answerCallback(callbackId, INVALID);
            return;
        }
        client.answerCallback(callbackId, null);
        handle(owner, new Identity(owner.getId(),chat), messageId, action, null);
    }

    private boolean handle(User owner, Identity key, Long messageId, Action action, JsonNode input) {
        Lock lock = locks.get(key);
        lock.lock();
        var original = SecurityContextHolder.getContext();
        try {
            Prompt previous = prompts.getIfPresent(key);
            if (previous!=null && (previous.submitted || previous.draft!=null && !previous.draft.expiresAt().isAfter(java.time.Instant.now()))) {
                prompts.invalidate(key);
                previous=null;
            }
            if (input != null && (previous == null || !previous.acceptsInput())) return false;
            if (input != null && owner.getRole()==Role.CREATOR && !input.has("text")
                    && !"proof".equals(previous.action.op())) return false;
            if (action!=null && messageId==null && previous!=null && !previous.files().isEmpty()) {
                // В текущем чате сразу открываем проверку. После перезапуска доступно явное восстановление.
                messageId = previous.messageId;
                action = new Action("areview",previous.action.args());
            }
            // Отчёт о предыдущей партии может прийти во время набора следующей.
            if (messageId != null && previous != null && !previous.files().isEmpty()
                    && !("aqueue".equals(action.op()) && messageId.equals(previous.messageId))
                    && (!messageId.equals(previous.messageId)
                        || !List.of("areview","asend","acancel").contains(action.op())
                        || action.args().size()<2 || !action.args().subList(0,2).equals(previous.action.args()))) {
                throw new IllegalArgumentException("Сначала проверьте список или отмените текущую партию в её карточке.");
            }
            if (input != null && previous.messageId != null && input.path("message_id").asLong() <= previous.messageId)
                return false;
            // Те же сервисы проверки владения профилем и управления бюджетом, что у сайта.
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(owner.getUsername(),null,List.of()));
            SecurityContextHolder.setContext(context);

            var c = new BrandChat(owner,client,key.chat(),input == null ? messageId : previous.messageId,json,service,previous);
            Action a = input == null ? action : previous.action;
            if (!owner.getRole().implies(Role.CREATOR) && !owner.getRole().implies(Role.CUSTOMER))
                throw new IllegalArgumentException("Для этого раздела нужна учётная запись креатора или рекламодателя.");
            if (a.op().equals("menu")) menu(c,a.number(0));
            else if (a.op().startsWith("a") && owner.getRole().implies(Role.CUSTOMER)) advertiser.handle(c,a,input);
            else if (!a.op().startsWith("a") && owner.getRole().implies(Role.CREATOR)) creator.handle(c,a,input);
            else throw new IllegalArgumentException("Для этого раздела нужна учётная запись креатора или рекламодателя.");
            if (c.next == null) prompts.invalidate(key);
            else prompts.put(key,c.next);
        } catch (ResponseStatusException e) {
            error(key, e.getStatusCode().is4xxClientError() ? e.getReason() : null);
        } catch (IllegalArgumentException e) {
            error(key, e.getMessage());
        } catch (RuntimeException e) {
            log.warn("Ошибка раздела бренд-аккаунтов Telegram ({})", e.getClass().getSimpleName());
            error(key, null);
        } finally {
            SecurityContextHolder.setContext(original);
            lock.unlock();
        }
        return true;
    }

    private void error(Identity key, String reason) {
        client.sendMessage(key.chat(), escape(reason == null ? "Не удалось выполнить действие. Проверьте карточку и повторите."
                : shortText(reason,500)), keyboard(List.of(List.of(menuButton()))), null);
    }

    private void menu(BrandChat c, int page) {
        List<JsonNode> offers = service.campaigns(c.owner.getId()).stream().map(m -> (JsonNode) json.valueToTree(m)).toList();
        String text = "<b>Бренд-аккаунты</b> · готовый контент\n\n";
        for (var offer : c.page(offers,page,n -> btn("Страница " + (n+1),"menu",n)))
            c.add(str(offer,"title"), offer.path("owner").asBoolean() ? "aoffer" : "offer", id(offer));
        if (c.owner.getRole().implies(Role.CUSTOMER)) {
            c.add("＋ Создать оффер","anew");
            c.add("Мои загрузки","aqueue");
            text += "Откройте оффер, чтобы добавить профили бренда, загрузить контент или посмотреть статистику.";
        } else {
            text += "Выберите оффер и профиль бренда. Привяжите отдельный аккаунт в соцсети и получите готовые ролики для публикации.";
        }
        if (offers.isEmpty()) text += "\n\nСейчас список офферов пуст.";
        c.show(text);
    }
}
