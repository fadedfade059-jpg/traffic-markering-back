package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.config.ModerationProperties;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.controller.TelegramWebhookController;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.delivery.DeliveryGuard.Blocked;
import ru.trafficmarkering.service.delivery.DeliveryGuard.Bot;
import ru.trafficmarkering.service.moderation.ModerationTelegram;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TestTelegramStartupTest {
    private final ObjectMapper json = new ObjectMapper();
    private final MockEnvironment env = new MockEnvironment();
    private final StudioProperties a = new StudioProperties();
    private final ModerationProperties b = new ModerationProperties();
    private final List<String> calls = new ArrayList<>();
    private final String host = "https://offernow.up.railway.app";
    private String firstName = "offernow_test_bot";
    private String firstUrl = host + StudioBotInfo.WEBHOOK_PATH;
    private String secondName = "fixture_test_bot";
    private String secondUrl = host + ModerationTelegram.WEBHOOK_PATH;
    private long secondId = 502;
    private boolean timeout, missingAck, wrongAfterWrite;
    private DeliveryGuard guard;
    private TelegramClient first, second;
    private StudioBotInfo studio;
    private ModerationTelegram moderation;
    private TestTelegramStartup startup;

    @BeforeEach void init() throws Exception {
        env.setActiveProfiles("offer-test");
        env.setProperty("offer.delivery.test-chats","8801,8802");
        env.setProperty("offer.delivery.studio-id","501");
        env.setProperty("offer.delivery.moderation-id","502");
        env.setProperty("offer.delivery.moderation-username","fixture_test_bot");
        env.setProperty("offer.delivery.register-webhooks","true");
        env.setProperty("offer.delivery.telegram-outbound","true");
        a.getTelegram().setBotToken("fixture-a");
        b.getTelegram().setBotToken("fixture-b");
        a.getTelegram().setWebhookBaseUrl(host); // Moderation uses the real fallback logic.
        build();
    }

    private void build() throws Exception {
        guard=new DeliveryGuard(env);
        first=new TelegramClient(a,json,guard);
        studio=new StudioBotInfo(a,first,host,host);
        ReflectionTestUtils.setField(studio,"guard",guard);
        moderation=new ModerationTelegram(b,a,json,host,null,guard);
        second=moderation.client();
        fake(first,true);
        fake(second,false);
        startup=new TestTelegramStartup(guard,env,studio,first,moderation,a,b);
    }

    @SuppressWarnings("unchecked")
    private void fake(TelegramClient client,boolean primary) throws Exception {
        HttpClient mockHttp=mock(HttpClient.class);
        ReflectionTestUtils.setField(client,"http",mockHttp);
        when(mockHttp.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(inv->{
            HttpRequest request=inv.getArgument(0);
            String path=request.uri().getPath();
            String op=path.substring(path.lastIndexOf('/')+1);
            calls.add((primary?"a.":"b.")+op);
            if (timeout && op.equals("editMessageText")) throw new HttpTimeoutException("not-for-logs");
            Object result=switch (op) {
                case "getMe" -> Map.of("id",primary?501:secondId,"is_bot",true,
                        "username",primary?firstName:secondName);
                case "getWebhookInfo" -> Map.of("url",primary?firstUrl:
                        wrongAfterWrite && calls.contains("b.setWebhook")?"":secondUrl);
                case "sendMessage","sendVideo","sendRichMessage" -> missingAck?Map.of():Map.of("message_id",8);
                default -> true;
            };
            HttpResponse<byte[]> reply=mock(HttpResponse.class);
            when(reply.statusCode()).thenReturn(200);
            when(reply.body()).thenReturn(json.writeValueAsBytes(Map.of("ok",true,"result",result)));
            return reply;
        });
    }

    private void privateStudio() throws Exception {
        env.setProperty("RAILWAY_ENVIRONMENT_ID",DeliveryGuard.DEVELOPMENT);
        env.setProperty("offer.delivery.studio-only","true");
        env.setProperty("offer.delivery.studio-chat","8801");
        env.setProperty("offer.delivery.studio-until",java.time.Instant.now().plusSeconds(1200).toString());
        a.getTelegram().setBotToken("501:fixture");
        build();
    }

    @Test void privateStudioChecksOneBotAndExistingHookWithoutRegistrationOrBackgroundAccess() throws Exception {
        privateStudio();
        startup.check();
        assertThat(calls).containsExactly("a.getMe","a.getWebhookInfo");
        assertThat(first.enabled()).isTrue();
        assertThat(second.enabled()).isFalse();
        assertThatThrownBy(()->first.sendMessage(8801,"fixture",null,null)).isInstanceOf(Blocked.class);
        StudioBot bot=mock(StudioBot.class);
        TelegramWebhookController webhook=new TelegramWebhookController(studio,bot);
        ReflectionTestUtils.setField(webhook,"guard",guard);
        var message=json.valueToTree(Map.of("message",Map.of("from",Map.of("id",8801,"is_bot",false),
                "chat",Map.of("id",8801,"type","private"),"text","/id","date",java.time.Instant.now().getEpochSecond()+1)));
        assertThat(webhook.update(null,message).getStatusCode().value()).isEqualTo(401);
        assertThat(guard.studioActivated()).isFalse();
        assertThat(webhook.update(studio.webhookSecret(),message).getStatusCode().value()).isEqualTo(200);
        verify(bot).accept(message);
        first.sendMessage(8801,"fixture",null,null);
        assertThatThrownBy(()->first.sendMessage(8802,"fixture",null,null)).isInstanceOf(Blocked.class);
        assertThatThrownBy(()->second.sendMessage(8801,"fixture",null,null)).isInstanceOf(Blocked.class);
        assertThat(guard.allowsChat(8801)).isFalse();
        assertThat(calls).containsExactly("a.getMe","a.getWebhookInfo","a.sendMessage");
    }

    @Test void privateStudioRejectsWrongIdentityRoutesAndDisabledSend() throws Exception {
        privateStudio();
        env.setProperty("offer.delivery.telegram-outbound","false");
        startup.check();
        env.setProperty("offer.delivery.telegram-outbound","true");
        ReflectionTestUtils.setField(studio,"siteUrl",host+".invalid");
        startup.check();
        assertThat(calls).isEmpty();
        build();
        firstName="unrelated_test_bot";
        startup.check();
        assertThat(first.enabled()).isFalse();
        firstName="offernow_test_bot";
        a.getTelegram().setBotToken("503:fixture");
        build();
        startup.check();
        assertThat(first.enabled()).isFalse();
        privateStudio();
        firstUrl=host+"/wrong";
        startup.check();
        assertThat(first.enabled()).isFalse();
        assertThat(calls).containsExactly("a.getMe","a.getMe","a.getMe","a.getWebhookInfo");
    }

    @Test void developmentAutoEnablesEvenWhenProfileOmittedAndBadListsFailClosed() {
        assertThat(new DeliveryGuard(new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_ID",DeliveryGuard.DEVELOPMENT))
                .allowsChat(1)).isFalse();
        assertThat(new DeliveryGuard(new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_NAME","Development"))
                .allowsEmail("other@example.test")).isFalse();
        assertThat(new DeliveryGuard(new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_NAME","production"))
                .restricted()).isFalse();
        for (String csv:List.of("","8801,","8801,-1","8801,*","8801,not-a-chat","0")) {
            env.setProperty("offer.delivery.test-chats",csv);
            assertThat(new DeliveryGuard(env).chats()).isEmpty();
        }
    }

    @Test void regularListenersStayQuietAndBothIdentitiesAndRoutesPrecedeRegistration() {
        studio.register();
        moderation.register();
        assertThatThrownBy(()->first.sendMessage(8801,"fixture",null,null)).isInstanceOf(Blocked.class);
        assertThat(calls).isEmpty();
        startup.check();
        assertThat(calls).containsExactly("a.getMe","a.getWebhookInfo","b.getMe","b.getWebhookInfo",
                "a.setWebhook","b.setWebhook","a.getWebhookInfo","b.getWebhookInfo");
        assertThat(first.enabled() && second.enabled()).isTrue();
        assertThat(first.sendMessage(8801,"fixture",null,null).path("message_id").asLong()).isEqualTo(8);
        assertThat(second.sendMessage(8802,"fixture",null,null).path("message_id").asLong()).isEqualTo(8);
    }

    @Test void wrongSecondIdentityIdOrExistingHookPreventsBothRegistrations() {
        secondName="other_bot";
        startup.check();
        secondName="fixture_test_bot";
        secondId=501;
        startup.check();
        secondId=502;
        for (String url : List.of("",host+".example.test"+ModerationTelegram.WEBHOOK_PATH,
                host+StudioBotInfo.WEBHOOK_PATH,host+ModerationTelegram.WEBHOOK_PATH+"?unexpected")) {
            secondUrl=url;
            startup.check();
        }
        assertThat(calls).doesNotContain("a.setWebhook","b.setWebhook");
        assertThat(first.enabled() || second.enabled()).isFalse();
        assertThatThrownBy(()->second.sendMessage(8802,"fixture",null,null)).isInstanceOf(Blocked.class);
    }

    @Test void unknownAfterRegistrationLeavesBothDisabled() {
        wrongAfterWrite=true;
        startup.check();
        assertThat(first.enabled() || second.enabled()).isFalse();
        assertThat(calls).filteredOn(s->s.endsWith("setWebhook")).hasSize(2);
    }

    @Test void invalidLocalRouteApiOrEmptyAllowlistMakesNoNetworkCall() throws Exception {
        b.getTelegram().setWebhookBaseUrl(host+"@other.example.test");
        startup.check();
        b.getTelegram().setWebhookBaseUrl("");
        a.getTelegram().setApiUrl("https://api.telegram.org.example.test");
        build();
        startup.check();
        a.getTelegram().setApiUrl("https://api.telegram.org");
        env.setProperty("offer.delivery.test-chats","");
        build();
        startup.check();
        assertThat(calls).isEmpty();
        assertThat(first.enabled() || second.enabled()).isFalse();
    }

    @Test void disablingRegistrationDoesNotImplicitlyEnableOrDisableSending() {
        a.getTelegram().setRegisterWebhook(false);
        b.getTelegram().setRegisterWebhook(false);
        env.setProperty("offer.delivery.telegram-outbound","false");
        env.setProperty("offer.delivery.register-webhooks","false");
        startup.check();
        assertThat(calls).isEmpty();
        assertThatThrownBy(()->second.sendMessage(8802,"fixture",null,null)).isInstanceOf(Blocked.class);
        env.setProperty("offer.delivery.telegram-outbound","true");
        env.setProperty("offer.delivery.register-webhooks","true");
        startup.check();
        second.sendMessage(8802,"fixture",null,null);
        assertThat(calls).doesNotContain("a.setWebhook","b.setWebhook").contains("b.sendMessage");
        env.setProperty("offer.delivery.telegram-outbound","false");
        env.setProperty("offer.delivery.register-webhooks","false");
        startup.check();
        assertThat(first.enabled() || second.enabled()).isFalse();
    }

    @Test void directAndMultipartCallsCannotBypassRecipientOrRegistrationGuard() {
        startup.check();
        calls.clear();
        for (TelegramClient c:List.of(first,second)) {
            assertThatThrownBy(()->c.call("sendMessage",Map.of("chat_id","8801"))).isInstanceOf(Blocked.class);
            assertThatThrownBy(()->c.call("forwardMessage",Map.of("chat_id",8801))).isInstanceOf(Blocked.class);
            assertThatThrownBy(()->c.call("setWebhook",Map.of("url",host))).isInstanceOf(Blocked.class);
            assertThatThrownBy(c::logOutFromCloud).isInstanceOf(Blocked.class);
            assertThatThrownBy(()->c.sendMessage(100,"fixture",null,null)).isInstanceOf(Blocked.class);
            assertThatThrownBy(()->c.sendVideo(100,Path.of("missing"),"a.mp4","",null,null)).isInstanceOf(Blocked.class);
            var file=new TelegramClient.RichVideo(null,Path.of("missing"));
            assertThatThrownBy(()->c.sendReview(100,file,file,"",null)).isInstanceOf(Blocked.class);
            assertThatThrownBy(()->c.editMessage(100,9,"",null)).isInstanceOf(Blocked.class);
            assertThatThrownBy(()->c.deleteMessage(100,9)).isInstanceOf(Blocked.class);
            assertThatThrownBy(()->c.answerCallback("unknown",null)).isInstanceOf(Blocked.class);
        }
        assertThat(calls).isEmpty();
        a.getTelegram().setBotToken("changed-fixture");
        assertThatThrownBy(()->first.sendMessage(8801,"fixture",null,null)).isInstanceOf(Blocked.class);
        assertThat(calls).isEmpty();
    }

    @Test void privateCallbackAnswersBoundToBotAndPermittedSenderOnce() throws Exception {
        startup.check();
        calls.clear();
        var bot=mock(StudioBot.class);
        var controller=new TelegramWebhookController(studio,bot);
        ReflectionTestUtils.setField(controller,"guard",guard);
        var update=json.readTree("""
                {"callback_query":{"id":"q","from":{"id":8801},"message":{"chat":{"id":8801,"type":"private"}}}}
                """);
        controller.update("invalid",update);
        controller.update(studio.webhookSecret(),json.readTree(update.toString().replace("8801","8899")));
        controller.update(studio.webhookSecret(),json.readTree(update.toString().replace("private","group")));
        controller.update(studio.webhookSecret(),json.readTree(update.toString().replaceFirst("8801","8802")));
        verifyNoInteractions(bot);
        controller.update(studio.webhookSecret(),update);
        verify(bot).accept(update);
        assertThatThrownBy(()->second.answerCallback("q",null)).isInstanceOf(Blocked.class);
        first.answerCallback("q",null);
        assertThatThrownBy(()->first.answerCallback("q",null)).isInstanceOf(Blocked.class);
        assertThat(calls).containsExactly("a.answerCallbackQuery");
    }

    @Test void unknownAckDoesNotTriggerFallbackAndDoesNotLeakTransportDetails() {
        startup.check();
        calls.clear();
        timeout=true;
        assertThatThrownBy(()->first.editMessage(8801,12,"fixture",null))
                .isInstanceOf(TelegramClient.TelegramException.class).hasMessageNotContaining("not-for-logs");
        assertThat(calls).containsExactly("a.editMessageText");
        missingAck=true;
        assertThatThrownBy(()->first.sendMessage(8801,"fixture",null,null))
                .isInstanceOfSatisfying(TelegramClient.TelegramException.class,e->assertThat(e.getCode()).isZero());
        assertThat(calls).containsExactly("a.editMessageText","a.sendMessage");
    }
}
