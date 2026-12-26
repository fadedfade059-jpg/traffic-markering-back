package ru.trafficmarkering.service.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.service.delivery.DeliveryGuard.Blocked;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ru.trafficmarkering.service.delivery.DeliveryGuard.Bot.*;

class StudioOnlyDeliveryTest {
    private static final Instant START = Instant.parse("2026-03-04T11:00:00Z");
    private static final long OWNER = 8801, OTHER = 8802;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = mock(Clock.class);
    private final MockEnvironment env = new MockEnvironment()
            .withProperty("RAILWAY_ENVIRONMENT_ID",DeliveryGuard.DEVELOPMENT)
            .withProperty("offer.delivery.studio-only","true")
            .withProperty("offer.delivery.studio-chat","8801")
            .withProperty("offer.delivery.studio-until",START.plusSeconds(600).toString())
            // Even explicitly configured background / mail destinations must be inert.
            .withProperty("offer.delivery.test-chats","8801,8802")
            .withProperty("offer.delivery.test-emails","qa@example.test");
    private DeliveryGuard guard;

    @BeforeEach void start() {
        at(0);
        guard = new DeliveryGuard(env,clock);
    }

    private void at(int seconds) { when(clock.instant()).thenReturn(START.plusSeconds(seconds)); }

    private JsonNode message(long chat,long from,String type,String text,int seconds) {
        return json.valueToTree(Map.of("message",Map.of(
                "chat",Map.of("id",chat,"type",type),"from",Map.of("id",from,"is_bot",false),
                "date",START.plusSeconds(seconds).getEpochSecond(),"text",text)));
    }

    private JsonNode owner(String text,int seconds) {
        return message(OWNER,OWNER,"private",text,seconds);
    }

    private JsonNode button(String key,int seconds) {
        return json.valueToTree(Map.of("callback_query",Map.of(
                "id",key,"from",Map.of("id",OWNER),"message",owner("menu",seconds).path("message"))));
    }

    @Test void onlyExactDevelopmentSingleIdAndBoundedUtcDeadlineCanOpen() {
        for (String id : List.of("","0","-100","*","8801,8802","8801,8801"," 8801","8801x")) {
            assertClosed("offer.delivery.studio-chat",id);
        }
        for (String deadline : List.of("","brokenZ","2026-03-04T11:05:00",START.toString(),
                START.minusSeconds(1).toString(),START.plusSeconds(86401).toString())) {
            assertClosed("offer.delivery.studio-until",deadline);
        }
        assertClosed("RAILWAY_ENVIRONMENT_ID","");
        assertClosed("RAILWAY_ENVIRONMENT_ID","other-environment");
        assertClosed("offer.delivery.studio-only","tru");
        env.setProperty("offer.delivery.studio-until",START.plusSeconds(86400).toString());
        assertThat(new DeliveryGuard(env,clock).studioWindowOpen()).isTrue();
    }

    private void assertClosed(String key,String value) {
        String original = env.getProperty(key);
        env.setProperty(key,value);
        DeliveryGuard denied = new DeliveryGuard(env,clock);
        assertThat(denied.restricted()).isTrue();
        assertThat(denied.studioWindowOpen()).isFalse();
        assertThat(denied.chats()).isEmpty();
        assertThat(denied.allowsEmail("qa@example.test")).isFalse();
        assertThat(denied.accepts(STUDIO,owner("/id",1))).isFalse();
        env.setProperty(key,original);
    }

    @Test void onlyFreshPrivateIdCommandActivatesWithoutEnablingBackgroundWork() {
        at(150);
        assertThat(guard.studioWindowOpen()).isTrue();
        assertThat(guard.accepts(MODERATION,owner("/id",150))).isFalse();
        assertThat(guard.accepts(STUDIO,message(OTHER,OTHER,"private","/id",150))).isFalse();
        assertThat(guard.accepts(STUDIO,message(OWNER,OTHER,"private","/id",150))).isFalse();
        assertThat(guard.accepts(STUDIO,message(OWNER,OWNER,"group","/id",150))).isFalse();
        assertThat(guard.accepts(STUDIO,owner("/start",150))).isFalse();
        assertThat(guard.accepts(STUDIO,owner("/id token",150))).isFalse();
        assertThat(guard.accepts(STUDIO,button("old",150))).isFalse();
        for (int seconds : new int[]{-1,0,29,156}) {
            assertThat(guard.accepts(STUDIO,owner("/id",seconds))).isFalse();
        }
        assertThat(guard.allowsStudioChat(OWNER)).isFalse();
        assertThat(guard.accepts(STUDIO,owner("/id",150))).isTrue();
        assertThat(guard.allowsStudioChat(OWNER)).isTrue();
        assertThat(guard.allowsStudioChat(OTHER)).isFalse();
        assertThat(guard.accepts(STUDIO,owner("/brands",149))).isFalse();
        assertThat(guard.accepts(STUDIO,button("earlier",149))).isFalse();
        assertThat(guard.accepts(STUDIO,owner("/brands",150))).isTrue();
        assertThat(guard.accepts(MODERATION,owner("/brands",150))).isFalse();
        assertThat(guard.accepts(STUDIO,message(OTHER,OTHER,"private","/brands",150))).isFalse();
        assertThat(guard.chats()).isEmpty();
        assertThat(guard.allowsChat(OWNER)).isFalse();
        assertThatThrownBy(()->guard.requireChat(OWNER)).isInstanceOf(Blocked.class);
        assertThatThrownBy(()->guard.requireEmail("qa@example.test")).isInstanceOf(Blocked.class);
        DeliveryGuard restart = new DeliveryGuard(env,clock);
        assertThat(restart.allowsStudioChat(OWNER)).isFalse();
        assertThat(restart.accepts(STUDIO,owner("/id",150))).isFalse();
        assertThat(restart.accepts(STUDIO,button("restart",150))).isFalse();
    }

    @Test void callbackIsScopedSingleUseAndExpiresEvenIfQueued() {
        at(599);
        assertThat(guard.accepts(STUDIO,owner("/id",599))).isTrue();
        assertThat(guard.accepts(STUDIO,button("a",599))).isTrue();
        assertThatThrownBy(()->guard.requireCallback(MODERATION,"a")).isInstanceOf(Blocked.class);
        guard.requireCallback(STUDIO,"a");
        assertThatThrownBy(()->guard.requireCallback(STUDIO,"a")).isInstanceOf(Blocked.class);
        assertThat(guard.accepts(STUDIO,button("b",599))).isTrue();
        at(600);
        assertThat(guard.allowsStudioChat(OWNER)).isFalse();
        assertThat(guard.accepts(STUDIO,owner("/id",600))).isFalse();
        assertThat(guard.accepts(STUDIO,button("late",600))).isFalse();
        assertThatThrownBy(()->guard.requireCallback(STUDIO,"b")).isInstanceOf(Blocked.class);
    }

    @Test @SuppressWarnings("unchecked")
    void onlyVerifiedStudioCanReplyOnceActivatedAndOnlyUntilTheDeadline() throws Exception {
        StudioProperties.Telegram config = new StudioProperties.Telegram();
        config.setBotToken("501:fixture");
        config.setCustomEmoji(false);
        HttpClient http = mock(HttpClient.class);
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(json.writeValueAsBytes(Map.of("ok",true,"result",Map.of("message_id",1))));
        when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenReturn(response);
        TelegramClient first = new TelegramClient(config,json,guard,STUDIO);
        TelegramClient second = new TelegramClient(config,json,guard,MODERATION);
        for (TelegramClient client : List.of(first,second)) {
            ReflectionTestUtils.setField(client,"http",http);
            assertThat(client.enabled()).isFalse();
            ReflectionTestUtils.setField(client,"verified",true);
        }
        assertThat(first.enabled()).isTrue();
        assertThat(second.enabled()).isFalse();
        assertThatThrownBy(()->first.sendMessage(OWNER,"blocked",null,null)).isInstanceOf(Blocked.class);
        assertThatThrownBy(()->first.call("getFile",Map.of("file_id","test"))).isInstanceOf(Blocked.class);
        at(10);
        assertThat(guard.accepts(STUDIO,owner("/id",10))).isTrue();
        assertThatThrownBy(()->first.sendMessage(OTHER,"blocked",null,null)).isInstanceOf(Blocked.class);
        assertThatThrownBy(()->second.sendMessage(OWNER,"blocked",null,null)).isInstanceOf(Blocked.class);
        assertThat(first.sendMessage(OWNER,"ok",null,null).path("message_id").asInt()).isEqualTo(1);
        at(600);
        assertThat(first.enabled()).isFalse();
        assertThatThrownBy(()->first.sendMessage(OWNER,"late",null,null)).isInstanceOf(Blocked.class);
        verify(http,times(1)).send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class));
    }

    @Test void standardAndSharedModesPreserveTheirOriginalDestinations() {
        env.setProperty("offer.delivery.studio-only","false");
        DeliveryGuard shared = new DeliveryGuard(env,clock);
        assertThat(shared.studioOnly()).isFalse();
        assertThat(shared.allowsStudioChat(OTHER)).isTrue();
        assertThat(shared.allowsEmail("qa@example.test")).isTrue();
        assertThat(shared.accepts(MODERATION,owner("/start",0))).isTrue();
        assertThat(DeliveryGuard.standard().restricted()).isFalse();
        assertThat(DeliveryGuard.standard().allowsStudioChat(42)).isTrue();
    }
}
