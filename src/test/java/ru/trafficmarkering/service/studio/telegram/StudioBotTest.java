package ru.trafficmarkering.service.studio.telegram;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.studio.StudioChatDraft;
import ru.trafficmarkering.model.studio.StudioProfile;
import ru.trafficmarkering.repository.StudioChatDraftRepository;
import ru.trafficmarkering.repository.StudioJobRepository;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService;
import ru.trafficmarkering.service.studio.StudioService;
import ru.trafficmarkering.service.studio.StudioStorage;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StudioBotTest {

    private final ObjectMapper json = new ObjectMapper();

    @Mock private TelegramClient client;
    @Mock private StudioService studio;
    @Mock private TrafficLinkService traffic;
    @Mock private StudioNotifier notifier;
    @Mock private StudioStorage storage;
    @Mock private StudioProfileRepository profiles;
    @Mock private StudioChatDraftRepository drafts;
    @Mock private StudioJobRepository jobs;
    @Mock private UserRepository users;
    @Mock private ru.trafficmarkering.service.auth.telegram.TelegramAuthService authService;

    private StudioBot bot;
    private final User user = User.builder().id(7L).role(Role.CREATOR).name("Аня").username("anya@example.com").build();

    @BeforeEach
    void setUp() {
        bot = new StudioBot(client, studio, notifier, storage, profiles, drafts, jobs, users, new StudioProperties(),
                "https://dev.getoffer.now", new TelegramAuthBot(client, authService), traffic,
                org.mockito.Mockito.mock(ru.trafficmarkering.brand.bot.BrandBot.class));
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(drafts.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void restrictedBotErrorsDoNotLogChatIdsPrivateMessagesOrStackTraces() throws Exception {
        var guard = new DeliveryGuard(new MockEnvironment().withProperty("offer.delivery.studio-only", "true"));
        ReflectionTestUtils.setField(bot, "guard", guard);
        var loginBot = new TelegramAuthBot(client, authService);
        ReflectionTestUtils.setField(loginBot, "guard", guard);
        when(client.sendMessage(eq(555L), any(), any(), isNull()))
                .thenThrow(new TelegramClient.TelegramException(0, "private-response"));
        when(authService.openFromBot(any(), isNull())).thenThrow(new IllegalStateException("private-error"));
        var logger = (Logger) LoggerFactory.getLogger(StudioBot.class);
        var loginLogger = (Logger) LoggerFactory.getLogger(TelegramAuthBot.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        loginLogger.addAppender(events);
        try {
            bot.handle(message("\"text\":\"/id\""));
            bot.handle(message("\"text\":\"/login\""));
            loginBot.askSourceConsent(555L, java.util.UUID.randomUUID());
            assertThat(events.list).hasSize(3).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain("555", "private-response", "private-error");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(events);
            loginLogger.detachAppender(events);
            events.stop();
        }
    }

    private JsonNode message(String extra) throws Exception {
        return json.readTree("{\"update_id\":1,\"message\":{\"message_id\":10,\"chat\":{\"id\":555,\"type\":\"private\"},"
                + "\"from\":{\"id\":555,\"username\":\"anya\"}," + extra + "}}");
    }

    @Test
    void campaignLinkOffersOptionalAnalyticsBeforeChoosingRole() throws Exception {
        String code = "AbcdEFGhijk12345";
        when(traffic.recordVisit(eq(code), any())).thenReturn(true);
        bot.handle(message("\"text\":\"/start src_" + code + "\""));
        var event = ArgumentCaptor.forClass(java.util.UUID.class);
        verify(traffic).recordVisit(eq(code), event.capture());
        ArgumentCaptor<Object> buttons = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(555L), contains("Добро пожаловать"), buttons.capture(), isNull());
        JsonNode markup = json.valueToTree(buttons.getValue());
        List<String> actions = markup.findValuesAsText("callback_data");
        assertThat(actions).hasSize(2);
        when(authService.openFromBot(any(), isNull(), eq(event.getValue()))).thenReturn(
                new TelegramAuthService.BotStep(TelegramAuthService.Step.CHOOSE_ACCOUNT, "confirm", null, null, null, null));
        bot.handle(json.valueToTree(Map.of("callback_query", Map.of(
                "id", "answer", "from", Map.of("id", 555L), "data", actions.get(0),
                "message", Map.of("chat", Map.of("type", "private", "id", 555L),
                        "message_id", 9L, "reply_markup", markup)))));
        verify(authService).openFromBot(any(), isNull(), eq(event.getValue()));
        verify(client).editMessage(eq(555L), eq(9L), contains("не привязан"),
                argThat(m -> m.toString().contains("au:confirm:cu") && m.toString().contains("au:confirm:cr")));
    }

    @Test
    void startWithLinkCodeConfirmsLink() throws Exception {
        when(studio.confirmTelegramLink("link_abc", 555L, "anya")).thenReturn(7L);
        bot.handle(message("\"text\":\"/start link_abc\""));
        verify(client).sendMessage(eq(555L), contains("привязан"), any(), isNull());
    }

    @Test
    void emailLoginWithTelegramIsAnnouncedInChat() {
        new TelegramAuthBot(client, authService).onLinked(
                new ru.trafficmarkering.service.auth.telegram.TelegramLinkedEvent(555L, "Аня", "anya@example.com", true));
        verify(client).sendMessage(eq(555L), contains("вы вошли на сайт"), any(), isNull());
    }

    @Test
    void unlinkedUserIsOfferedLoginOrRegistration() throws Exception {
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.empty());
        when(authService.openFromBot(any(), isNull())).thenReturn(new TelegramAuthService.BotStep(
                TelegramAuthService.Step.CHOOSE_ACCOUNT, "abc", null, null, null, null));
        bot.handle(message("\"text\":\"/jobs\""));
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(555L), contains("не привязан"), markup.capture(), isNull());
        assertThat(markup.getValue().toString()).contains("au:abc:have", "au:abc:cr", "au:abc:cu")
                .doesNotContain("au:abc:no");
    }

    @Test
    void creatorStartLinkGreetsCreator() throws Exception {
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.empty());
        when(authService.openFromBot(any(), eq(ru.trafficmarkering.model.Role.CREATOR))).thenReturn(new TelegramAuthService.BotStep(
                TelegramAuthService.Step.CHOOSE_ACCOUNT, "abc", null, ru.trafficmarkering.model.Role.CREATOR, null, null));
        bot.handle(message("\"text\":\"/start creator\""));
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(555L), contains("Привет, креатор"), markup.capture(), isNull());
        assertThat(markup.getValue().toString()).contains("au:abc:cr", "au:abc:have").doesNotContain("au:abc:cu");
    }

    @Test
    void customerStartLinkGreetsCustomer() throws Exception {
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.empty());
        when(authService.openFromBot(any(), eq(ru.trafficmarkering.model.Role.CUSTOMER))).thenReturn(new TelegramAuthService.BotStep(
                TelegramAuthService.Step.CHOOSE_ACCOUNT, "abc", null, ru.trafficmarkering.model.Role.CUSTOMER, null, null));
        bot.handle(message("\"text\":\"/start customer\""));
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(555L), contains("для рекламодателей"), markup.capture(), isNull());
        assertThat(markup.getValue().toString()).contains("au:abc:cu").doesNotContain("au:abc:cr");
    }

    @Test
    void startFromSiteAsksConfirmationForLinkedAccount() throws Exception {
        when(authService.openFromSite(eq("abc"), any())).thenReturn(new TelegramAuthService.BotStep(
                TelegramAuthService.Step.CONFIRM_LOGIN, "abc", user, null, null, "Chrome, macOS"));
        bot.handle(message("\"text\":\"/start auth_abc\""));
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(555L), contains("Chrome, macOS"), markup.capture(), isNull());
        assertThat(markup.getValue().toString()).contains("au:abc:ok", "au:abc:no");
    }

    @Test
    void foreignTelegramCannotPressLoginButton() throws Exception {
        when(authService.decide(eq("abc"), eq("ok"), any())).thenReturn(new TelegramAuthService.BotStep(
                TelegramAuthService.Step.FOREIGN, null, null, null, null, null));
        bot.handle(json.readTree("{\"update_id\":2,\"callback_query\":{\"id\":\"cb\",\"data\":\"au:abc:ok\","
                + "\"from\":{\"id\":999},\"message\":{\"message_id\":3,\"chat\":{\"id\":999}}}}"));
        verify(client).answerCallback(eq("cb"), contains("другого"));
        verify(client, never()).editMessage(anyLong(), anyLong(), any(), any());
    }

    @Test
    void videoWithoutAutoTemplateOffersModes() throws Exception {
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.of(StudioProfile.builder().userId(7L).telegramId(555L).build()));
        when(studio.profile(7L)).thenReturn(StudioProfile.builder().userId(7L).build());
        when(studio.ownTemplates(7L)).thenReturn(List.of());
        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000,\"file_name\":\"clip.mp4\"}"));
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(555L), contains("Как смонтировать"), markup.capture(), eq(10L));
        String buttons = markup.getValue().toString();
        assertThat(buttons).contains("9:16 · видео в круге").contains(":q:circle");
        verify(drafts).save(any(StudioChatDraft.class));
    }

    @Test
    void oversizedVideoIsRejectedBeforeDownload() throws Exception {
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.of(StudioProfile.builder().userId(7L).telegramId(555L).build()));
        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":30000000}"));
        verify(client).sendMessage(eq(555L), contains("больше 20 МБ"), argThat(markup -> markup.toString().contains("web_app")), eq(10L));
        verify(client, never()).download(any(), any(), anyLong());
    }

    @Test
    void customerGetsNotificationsBotWithoutVideoEditing() throws Exception {
        User customer = User.builder().id(8L).role(Role.CUSTOMER).name("Босс").username("boss@example.com").build();
        when(users.findById(8L)).thenReturn(Optional.of(customer));
        when(profiles.findByTelegramId(555L)).thenReturn(Optional.of(StudioProfile.builder().userId(8L).telegramId(555L).build()));
        bot.handle(message("\"video\":{\"file_id\":\"F1\",\"file_size\":1000}"));
        verify(client).sendMessage(eq(555L), contains("доступен креаторам"), any(), isNull());
        verify(client, never()).download(any(), any(), anyLong());
        verify(drafts, never()).save(any());
    }

    @Test
    void groupChatsAreIgnored() throws Exception {
        bot.handle(json.readTree("{\"update_id\":2,\"message\":{\"message_id\":1,\"chat\":{\"id\":-1,\"type\":\"group\"},"
                + "\"from\":{\"id\":555},\"text\":\"/start\"}}"));
        verify(client, never()).sendMessage(anyLong(), any(), any(), any());
    }

    @Test
    void quickModesMatchOriginalBot() {
        assertThat(StudioBot.QUICK_MODES.keySet()).containsExactly("small", "compact", "vertical", "circle");
        assertThat(StudioBot.QUICK_MODES.get("compact").settings().getSizeLimit()).isEqualTo(25);
        assertThat(StudioBot.QUICK_MODES.get("circle").settings().getShape()).isEqualTo("circle");
        assertThat(("d:" + java.util.UUID.randomUUID() + ":t:" + StudioBot.shortId(java.util.UUID.randomUUID())).length())
                .isLessThanOrEqualTo(64);
        assertThat(Map.of()).isEmpty();
    }
}
