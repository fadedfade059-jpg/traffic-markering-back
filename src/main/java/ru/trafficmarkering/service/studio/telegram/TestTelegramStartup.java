package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.delivery.DeliveryGuard.Bot;
import ru.trafficmarkering.service.moderation.ModerationTelegram;

/** Only inspect explicitly enabled test identities. Never take over an empty or foreign webhook. */
@Component
@RequiredArgsConstructor
@Slf4j
public class TestTelegramStartup {
    private final DeliveryGuard guard;
    private final Environment env;
    private final StudioBotInfo studio;
    private final TelegramClient client;
    private final ModerationTelegram moderation;
    private final StudioProperties studioProperties;
    private final ModerationProperties moderationProperties;

    static String expectedUrl(Bot bot) {
        return "https://offernow.up.railway.app" +
                (bot == Bot.STUDIO ? StudioBotInfo.WEBHOOK_PATH : ModerationTelegram.WEBHOOK_PATH);
    }

    private boolean option(String key) {
        return "true".equalsIgnoreCase(env.getProperty("offer.delivery."+key));
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void check() {
        if (!guard.restricted()) return;
        client.verified(false);
        boolean send = option("telegram-outbound");
        boolean register = option("register-webhooks");
        TelegramClient second = moderation.client();
        if (second != null) second.verified(false);
        if (guard.studioOnly()) {
            checkPrivateStudio(send);
            return;
        }
        if (second == null || (!send && !register) || guard.chats().isEmpty()) return;
        try {
            String name = env.getProperty("offer.delivery.moderation-username","");
            String studioId = env.getProperty("offer.delivery.studio-id","");
            String moderationId = env.getProperty("offer.delivery.moderation-id","");
            if (!name.matches("(?i)(?=[a-z0-9_]{5,32}$)[a-z0-9_]*test[a-z0-9_]*bot")
                    || name.equalsIgnoreCase("offernow_test_bot") || studioId.equals(moderationId)
                    || !studioId.matches("[1-9][0-9]{0,15}") || !moderationId.matches("[1-9][0-9]{0,15}")
                    || !expectedUrl(Bot.STUDIO).equals(studio.webhookUrl())
                    || !expectedUrl(Bot.MODERATION).equals(moderation.webhookUrl())) throw new DeliveryGuard.Blocked();
            var firstConfig = studioProperties.getTelegram();
            var secondConfig = moderationProperties.getTelegram();
            verify(client,firstConfig,studioId,"offernow_test_bot",Bot.STUDIO);
            verify(second,secondConfig,moderationId,name,Bot.MODERATION);
            if (register) {
                if (firstConfig.isRegisterWebhook()) client.registerTestHook(studio.webhookUrl(),studio.webhookSecret());
                if (secondConfig.isRegisterWebhook()) second.registerTestHook(moderation.webhookUrl(),moderation.webhookSecret());
                checkHook(client,Bot.STUDIO);
                checkHook(second,Bot.MODERATION);
            }
            client.verified(send);
            second.verified(send);
            log.info("Test Telegram identities and webhook destinations matched. Outbound enabled: {}",send);
        } catch (RuntimeException rejected) {
            log.warn("Test Telegram validation failed. Delivery remains disabled.");
        }
    }

    // Separate from the shared two-bot allowlist. No registrations, no second identity, no outbound on startup.
    private void checkPrivateStudio(boolean send) {
        if (!send || !guard.studioWindowOpen()) {
            log.info("Private studio window closed");
            return;
        }
        if (!studio.hasDevelopmentSite() || !expectedUrl(Bot.STUDIO).equals(studio.webhookUrl())) {
            log.warn("Private studio route rejected");
            return;
        }
        try {
            String name = studioProperties.getTelegram().getBotUsername();
            if (name != null && !name.isBlank() && !"offernow_test_bot".equalsIgnoreCase(name.strip().replaceFirst("^@","")))
                throw new DeliveryGuard.Blocked();
            JsonNode me = client.inspect("getMe");
            JsonNode id = me.path("id");
            if (!me.path("is_bot").isBoolean() || !me.path("is_bot").booleanValue()
                    || !id.isIntegralNumber() || !id.canConvertToLong() || !client.matchesBotId(id.longValue())
                    || !"offernow_test_bot".equalsIgnoreCase(me.path("username").asText()))
                throw new DeliveryGuard.Blocked();
        } catch (RuntimeException rejected) {
            log.warn("Private studio identity rejected");
            return;
        }
        try {
            checkHook(client,Bot.STUDIO);
            client.verified(true);
            log.info("Private studio verified awaiting activation");
        } catch (RuntimeException rejected) {
            log.warn("Private studio existing hook rejected");
        }
    }

    private static void verify(TelegramClient transport,StudioProperties.Telegram config,String id,String name,Bot role) {
        String configured = config.getBotUsername();
        if (configured!=null && !configured.isBlank() && !name.equalsIgnoreCase(configured.strip().replaceFirst("^@","")))
            throw new DeliveryGuard.Blocked();
        JsonNode me = transport.inspect("getMe");
        if (!me.path("is_bot").isBoolean() || !me.path("is_bot").booleanValue()
                || !me.path("id").isIntegralNumber() || !id.equals(me.path("id").asText())
                || !name.equalsIgnoreCase(me.path("username").asText())) throw new DeliveryGuard.Blocked();
        checkHook(transport,role);
    }

    private static void checkHook(TelegramClient transport,Bot role) {
        if (!expectedUrl(role).equals(transport.inspect("getWebhookInfo").path("url").asText()))
            throw new DeliveryGuard.Blocked();
    }
}
