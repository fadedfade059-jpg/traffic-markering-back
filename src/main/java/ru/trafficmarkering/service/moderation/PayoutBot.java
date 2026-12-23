package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.service.moderation.PayoutDesk.Card;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;
import ru.trafficmarkering.util.MoneyUtil;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ru.trafficmarkering.service.moderation.PayoutDesk.PAGE_SIZE;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.button;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.escape;
import static ru.trafficmarkering.service.studio.telegram.TelegramClient.keyboard;

/** Личные чаты бота модерации. Отправку USDT выполняет финансист в своём кошельке. */
@Component
@RequiredArgsConstructor
class PayoutBot {
    private static final DateTimeFormatter MSK = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
            .withZone(ZoneId.of("Europe/Moscow"));
    private static final String REQUEST = "Чек выплаты";
    private final ModerationTelegram telegram;
    private final PayoutDesk desk;
    private final PayoutProofStorage proofs;
    private final PayoutWalletLinks wallets;
    private final PayoutTrials trials;
    private final PayoutTelegramLinks links;

    private TelegramClient client() {
        return telegram.client();
    }

    boolean message(long chat, String command, String argument, JsonNode message) {
        try {
            if ("/start".equals(command) && argument.startsWith(PayoutTelegramLinks.PREFIX)) {
                String code = links.open(chat, argument.substring(PayoutTelegramLinks.PREFIX.length()));
                client().sendMessage(chat, "<b>Подключение выплат Offer</b>\nКод для сайта — <code>" + code
                        + "</code>\nВернитесь в «Выплаты» и введите код в течение 10 минут с запроса ссылки."
                        + "\nНе передавайте код другим людям. Если вы не запрашивали его, проигнорируйте сообщение."
                        + "\nСпособ входа в Offer не изменится.", null, null);
                return true;
            }
            if ("/payouts".equals(command) || ("/start".equals(command) && "payouts".equals(argument))) {
                list(chat, 0, 0);
                return true;
            }
            JsonNode reply = message.path("reply_to_message");
            boolean receipt = reply.path("text").asText("").startsWith(REQUEST);
            if (reply.path("message_id").asLong() <= 0 || !(receipt || message.has("photo") || message.has("document"))) {
                return false;
            }
            long prompt = reply.path("message_id").asLong();
            var pending = desk.pending(chat, prompt);
            if (pending.isEmpty()) {
                if (receipt) throw PayoutDesk.stale();
                return false;
            }
            String hash = message.path("caption").asText("").strip();
            if (!hash.matches("[a-zA-Z0-9_+/=-]{1,255}") || hash.equalsIgnoreCase("0x")) {
                client().sendMessage(chat, "Ответьте на запрос чека ещё раз. В подписи нужен только TxID перевода.",
                        null, prompt);
                return true;
            }
            String key = proofs.store(message);
            UUID token = desk.prepare(chat, prompt, hash, key);
            Card card = desk.card(desk.actor(chat), pending.get());
            client().sendMessage(chat, "<b>Сверьте отправленный перевод</b>\n" + details(card)
                    + "\nАдрес <code>" + escape(card.address()) + "</code>\nTxID <code>" + escape(hash)
                    + "</code>\n\nПодтверждайте только после отправки USDT. Креатор увидит чек на сайте.",
                    keyboard(List.of(List.of(button("Подтверждаю отправку", "pay:confirm:" + token)),
                            List.of(button("К заявке", "pay:view:" + card.code())))), message.path("message_id").asLong());
        } catch (ResponseStatusException e) {
            client().sendMessage(chat, escape(e.getReason()), null, null);
        }
        return true;
    }

    boolean start(long chat) {
        if (desk.finance(chat).isEmpty()) return false;
        list(chat, 0, 0);
        return true;
    }

    void callback(String callback, long chat, long message, String data) {
        try {
            String[] parts = data.split(":", -1);
            if (parts.length < 3 || parts.length > 4) throw PayoutDesk.stale();
            String code = parts[2];
            User actor = desk.actor(chat);
            if ("list".equals(parts[1])) {
                int page = Integer.parseInt(code);
                if (page < 0) throw PayoutDesk.stale();
                list(chat, message, page);
            } else {
                String revision = parts.length == 4 ? parts[3] : "";
                if (PayoutTrials.matches(code)) {
                    trialAction(chat, message, actor, parts[1], code, revision);
                    client().answerCallback(callback, null);
                    return;
                }
                switch (parts[1]) {
                    case "view" -> show(chat, message, actor, desk.card(actor, code));
                    case "take" -> {
                        desk.take(chat, code);
                        show(chat, message, actor, desk.card(actor, code));
                    }
                    case "wallet" -> {
                        Card card = desk.card(actor, code);
                        card.requireOwner(actor, revision);
                        prepareTransfer(chat, message, card);
                    }
                    case "send" -> {
                        Card card = desk.card(actor, code);
                        card.requireOwner(actor, revision);
                        JsonNode prompt = client().sendMessage(chat, REQUEST + " <b>" + escape(code)
                                + "</b> · " + money(card.net()) + " USDT · " + card.network().label()
                                + "\nОтветьте на это сообщение одним фото или файлом JPEG, PNG, PDF до 8 МБ."
                                + " В подписи укажите TxID без ссылки. Запрос действует сутки.",
                                Map.of("force_reply", true, "input_field_placeholder", "Чек и TxID в подписи"), message);
                        desk.prompt(chat, card, prompt.required("message_id").asLong());
                    }
                    case "free" -> {
                        desk.card(actor, code).requireOwner(actor, revision);
                        client().editMessage(chat, message, "Вернуть заявку <b>" + escape(code)
                                + "</b> в очередь? Другой финансист сможет её оплатить. Если перевод уже начат, оставьте заявку за собой.",
                                keyboard(List.of(List.of(button("Не переводил, вернуть", "pay:release:" + code + ":" + revision)),
                                        List.of(button("Оставить за мной", "pay:view:" + code)))));
                    }
                    case "release" -> {
                        desk.release(chat, code, revision);
                        show(chat, message, actor, desk.card(actor, code));
                    }
                    case "confirm" -> {
                        String sent = desk.confirm(chat, UUID.fromString(code));
                        show(chat, message, actor, desk.card(actor, sent));
                    }
                    default -> throw PayoutDesk.stale();
                }
            }
            client().answerCallback(callback, null);
        } catch (ResponseStatusException e) {
            client().answerCallback(callback, e.getReason());
        } catch (IllegalArgumentException e) {
            client().answerCallback(callback, "Обновите очередь через /payouts");
        }
    }

    private void trialAction(long chat, long message, User user, String action, String code, String revision) {
        Card card = trials.card(user, code);
        switch (action) {
            case "view" -> { }
            case "take" -> trials.claim(user, code);
            case "release", "simulate", "sent" -> {
                card.requireOwner(user, revision);
                if ("simulate".equals(action)) {
                    client().editMessage(chat, message, details(card)
                            + "\n\n<b>Тестовая выплата.</b> Подтвердите имитацию отправки. Средства не спишутся.",
                            keyboard(List.of(List.of(button("Отметить тестовую отправку", "pay:sent:" + code + ":" + revision)),
                                    List.of(button("Назад", "pay:view:" + code)))));
                    return;
                }
                if ("sent".equals(action)) trials.sent(user, code, card.claimed());
                else trials.release(user, code, card.claimed());
            }
            case "finish" -> trials.finish(user, code);
            case "expire" -> trials.simulateOverdue(user, code);
            default -> throw PayoutDesk.stale();
        }
        show(chat, message, user, trials.card(user, code));
    }

    private void list(long chat, long message, int page) {
        List<Card> cards = desk.page(chat, page);
        StringBuilder text = new StringBuilder("<b>Выплаты креаторам</b> · МСК\n");
        var rows = new ArrayList<List<Map<String, Object>>>();
        if (cards.isEmpty()) text.append("\nНа этой странице нет открытых заявок.");
        for (Card c : cards.stream().limit(PAGE_SIZE).toList()) {
            text.append("\n<b>").append(escape(c.code())).append("</b> · ").append(money(c.net()))
                    .append(" USDT · ").append(c.network()).append("\nПодана ").append(MSK.format(c.created()))
                    .append(" · ").append(state(c)).append("\n");
            rows.add(List.of(button(c.code() + " · " + money(c.net()) + " " + c.network(), "pay:view:" + c.code())));
        }
        var nav = new ArrayList<Map<String, Object>>();
        if (page > 0) nav.add(button("←", "pay:list:" + (page - 1)));
        nav.add(button("Обновить", "pay:list:" + page));
        if (cards.size() > PAGE_SIZE) nav.add(button("→", "pay:list:" + (page + 1)));
        rows.add(nav);
        if (message == 0) client().sendMessage(chat, text.toString(), keyboard(rows), null);
        else client().editMessage(chat, message, text.toString(), keyboard(rows));
    }

    private void show(long chat, long message, User user, Card c) {
        String text = details(c) + "\n" + state(c);
        var rows = new ArrayList<List<Map<String, Object>>>();
        if (c.trial()) {
            text += "\n\n<b>Тестовая выплата.</b> Деньги не списываются, чек не нужен.";
            if (c.status() == WalletTransactionStatus.PENDING) {
                if (c.owner() == null) {
                    rows.add(List.of(button("Взять в работу", "pay:take:" + c.code())));
                } else {
                    rows.add(List.of(button("Имитировать перевод", "pay:simulate:" + c.code() + ":" + c.revision())));
                    rows.add(List.of(button("Вернуть в очередь", "pay:release:" + c.code() + ":" + c.revision())));
                }
            } else if (c.status() == WalletTransactionStatus.SENT) {
                rows.add(List.of(button("Подтвердить получение", "pay:finish:" + c.code())));
            }
        } else if (c.status() == WalletTransactionStatus.PENDING) {
            if (c.owner() == null) {
                rows.add(List.of(button("Взять в работу", "pay:take:" + c.code())));
            } else if (c.owner().equals(user.getId())) {
                String key = c.code() + ":" + c.revision();
                text += "\n\nПереведите <b>" + money(c.net()) + " USDT</b> в кошельке через <b>"
                        + c.network().label() + "</b>.\n<code>" + escape(c.address())
                        + "</code>\nПеред переводом обновите заявку и сверьте сеть и адрес. Если уже оплатили, приложите чек.";
                rows.add(List.of(copy("Адрес", c.address()), copy("Сумма", MoneyUtil.kopecksToString(c.net()))));
                rows.add(List.of(button("Подготовить перевод", "pay:wallet:" + key)));
                rows.add(List.of(button("Перевёл · приложить чек", "pay:send:" + key)));
                rows.add(List.of(button("Вернуть в очередь", "pay:free:" + key)));
            }
        } else if (c.txId() != null) {
            text += "\nTxID <code>" + escape(c.txId()) + "</code>";
        }
        rows.add(List.of(button("Обновить", "pay:view:" + c.code()), button("Все выплаты", "pay:list:0")));
        client().editMessage(chat, message, text, keyboard(rows));
    }

    private void prepareTransfer(long chat, long message, Card card) {
        var url = wallets.issue(chat, card);
        var rows = new ArrayList<List<Map<String, Object>>>();
        String text = details(card) + "\nАдрес <code>" + escape(card.address()) + "</code>";
        if (url.isPresent()) {
            String wallet = card.network() == ru.trafficmarkering.model.wallet.PayoutNetwork.TON ? "Tonkeeper" : "Trust Wallet";
            text += "\n\nПроверьте историю, токен, сеть, сумму и адрес в кошельке перед подписью."
                    + " Ссылка одноразовая, действует 2 минуты. Не пересылайте её.";
            rows.add(List.of(TelegramClient.urlButton("Открыть в " + wallet, url.get())));
        } else {
            text += "\n\nТестовая среда. Кошелёк не откроется. Не переводите реальные деньги.";
        }
        rows.add(List.of(button("Приложить чек", "pay:send:" + card.code() + ":" + card.revision())));
        rows.add(List.of(button("К заявке", "pay:view:" + card.code())));
        client().editMessage(chat, message, text, keyboard(rows));
    }

    private static Map<String, Object> copy(String label, String value) {
        return Map.of("text", "Копировать · " + label, "copy_text", Map.of("text", value));
    }

    private static String details(Card c) {
        return "<b>Выплата " + escape(c.code()) + "</b> · " + escape(c.creator())
                + "\nПодана " + MSK.format(c.created()) + " МСК"
                + (c.status() == WalletTransactionStatus.PENDING
                    ? "\nОтправить до " + MSK.format(c.due()) + " МСК (72 часа с подачи, включая выходные)"
                    : "\nСрок отправки " + MSK.format(c.due()) + " МСК")
                + (c.approved() == null || c.trial() ? "" : "\nПервое одобрение ролика в выплате " + MSK.format(c.approved()) + " МСК")
                + "\nСумма " + money(c.amount()) + " − комиссия " + money(c.commission()) + " − сеть " + money(c.fee())
                + "\nК переводу <b>" + money(c.net()) + " USDT · " + c.network().label() + "</b>";
    }

    private static String state(Card c) {
        if (c.status() == WalletTransactionStatus.SENT) return "Отправлена · ждём подтверждения креатора";
        if (c.status() != WalletTransactionStatus.PENDING) return c.status().getDescription();
        String status = c.owner() == null ? "В очереди" : "В работе у " + escape(c.ownerName());
        return status + (c.due().isAfter(Instant.now()) ? " · до " + MSK.format(c.due()) : " · срок истёк");
    }

    private static String money(long cents) {
        return MoneyUtil.kopecksToString(cents).replace('.', ',');
    }
}
