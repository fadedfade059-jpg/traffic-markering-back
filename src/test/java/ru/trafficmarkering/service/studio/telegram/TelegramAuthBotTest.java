package ru.trafficmarkering.service.studio.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService.BotStep;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService.Step;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService.TgUser;
import ru.trafficmarkering.service.auth.telegram.TelegramLinkedEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Экраны входа и регистрации через бота: что видит человек на каждом шаге */
class TelegramAuthBotTest {

    private final ObjectMapper json = new ObjectMapper();
    private final TelegramClient client = mock(TelegramClient.class);
    private final TelegramAuthService auth = mock(TelegramAuthService.class);
    private final TelegramAuthBot bot = new TelegramAuthBot(client, auth);
    private final User anya = User.builder().id(7L).role(Role.CREATOR).name("Аня <3").username("anya@example.com").build();
    private final User tgOnly = User.builder().id(8L).role(Role.CUSTOMER).name("Босс").username("tg:555").build();
    private JsonNode from;

    @BeforeEach
    void setUp() throws Exception {
        ReflectionTestUtils.setField(bot, "siteUrl", "https://getoffer.now/");
        from = json.readTree("{\"id\":555,\"username\":\"anya\",\"first_name\":\"Аня\",\"last_name\":\"К\"}");
    }

    private static BotStep step(Step step, User user, Role role, String url, String clientInfo) {
        return new BotStep(step, "A1", user, role, url, clientInfo);
    }

    /** Текст нового сообщения */
    private String sentText() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(client).sendMessage(eq(555L), text.capture(), any(), isNull());
        return text.getValue();
    }

    /** Кнопки нового сообщения: «текст|callback или url» */
    private List<String> sentButtons() {
        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).sendMessage(eq(555L), anyString(), markup.capture(), isNull());
        return buttons(markup.getValue());
    }

    @SuppressWarnings("unchecked")
    static List<String> buttons(Object markup) {
        List<String> out = new ArrayList<>();
        if (markup == null) {
            return out;
        }
        for (List<Map<String, Object>> row : (List<List<Map<String, Object>>>) ((Map<String, Object>) markup).get("inline_keyboard")) {
            for (Map<String, Object> button : row) {
                Object target = button.containsKey("callback_data") ? button.get("callback_data")
                        : button.containsKey("url") ? button.get("url") : ((Map<?, ?>) button.get("web_app")).get("url");
                out.add(button.get("text") + "|" + target);
            }
        }
        return out;
    }

    @Test
    void tgUserFromTelegramFields() {
        assertThat(TelegramAuthBot.tgUser(from)).isEqualTo(new TgUser(555L, "anya", "Аня", "К"));
    }

    @Test
    void startRoleRecognisesLinks() {
        assertThat(TelegramAuthBot.startRole(null)).isNull();
        assertThat(TelegramAuthBot.startRole(" Creator ")).isEqualTo(Role.CREATOR);
        assertThat(TelegramAuthBot.startRole("cr")).isEqualTo(Role.CREATOR);
        assertThat(TelegramAuthBot.startRole("advertiser")).isEqualTo(Role.CUSTOMER);
        assertThat(TelegramAuthBot.startRole("client")).isEqualTo(Role.CUSTOMER);
        assertThat(TelegramAuthBot.startRole("link_abc")).isNull();
    }

    @Test
    void openFromSiteConfirmsLoginWithDevice() {
        when(auth.openFromSite(eq("A1"), any())).thenReturn(step(Step.CONFIRM_LOGIN, anya, null, null, "Safari, iOS"));

        bot.openFromSite(555L, from, "auth_A1");

        assertThat(sentText()).contains("Вход на сайт Offer", "Аня &lt;3", "(anya@example.com)", "Устройство: Safari, iOS");
        assertThat(sentButtons()).containsExactly("✅ Войти|au:A1:ok", "Это не я|au:A1:no");
    }

    @Test
    void confirmLoginForTelegramOnlyAccountHidesLoginAndDevice() {
        when(auth.openFromSite(eq("A1"), any())).thenReturn(step(Step.CONFIRM_LOGIN, tgOnly, null, null, null));

        bot.openFromSite(555L, from, "auth_A1");

        assertThat(sentText()).contains("Босс").doesNotContain("tg:555").doesNotContain("Устройство");
    }

    @Test
    void chooseAccountFromSiteHasCancel() {
        when(auth.openFromSite(eq("A1"), any())).thenReturn(step(Step.CHOOSE_ACCOUNT, null, null, null, null));

        bot.openFromSite(555L, from, "auth_A1");

        assertThat(sentText()).contains("ещё не привязан");
        assertThat(sentButtons()).containsExactly("Я креатор — создать|au:A1:cr", "Я рекламодатель — создать|au:A1:cu",
                "У меня есть аккаунт|au:A1:have", "Отмена|au:A1:no");
    }

    @Test
    void loginFromBotForCustomerLinkOffersOneButton() {
        when(auth.openFromBot(any(), eq(Role.CUSTOMER))).thenReturn(step(Step.CHOOSE_ACCOUNT, null, Role.CUSTOMER, null, null));

        bot.login(555L, from, null, Role.CUSTOMER);

        assertThat(sentText()).contains("Offer для рекламодателей", "Создайте аккаунт одной кнопкой");
        assertThat(sentButtons()).containsExactly("✅ Создать аккаунт|au:A1:cu", "У меня есть аккаунт|au:A1:have");
    }

    @Test
    void loginLinkGivesMiniAppAndOneTimeLink() {
        when(auth.openFromBot(any(), isNull())).thenReturn(step(Step.LOGIN_LINK, anya, null, "https://getoffer.now/login?t=1", null));

        bot.login(555L, from, null);

        assertThat(sentText()).contains("Вы вошли как <b>Аня &lt;3</b>", "одноразовая ссылка");
        assertThat(sentButtons()).containsExactly("📱 Открыть Offer|https://getoffer.now/app",
                "Бренд-аккаунты|ba:menu",
                "🔐 Войти в браузере|https://getoffer.now/login?t=1");
    }

    @Test
    void loginEditsExistingMessage() {
        when(auth.openFromBot(any(), isNull())).thenReturn(step(Step.EMAIL_LINK, null, null, "https://getoffer.now/email", null));

        bot.login(555L, from, 33L);

        ArgumentCaptor<Object> markup = ArgumentCaptor.forClass(Object.class);
        verify(client).editMessage(eq(555L), eq(33L), org.mockito.ArgumentMatchers.contains("войдите по почте"), markup.capture());
        assertThat(buttons(markup.getValue())).containsExactly("Войти по почте|https://getoffer.now/email");
        verify(client, never()).sendMessage(anyLong(), anyString(), any(), any());
    }

    @Test
    void otherStepsHaveTheirTexts() {
        when(auth.decide(eq("A1"), eq("ok"), any())).thenReturn(step(Step.SITE_LOGGED_IN, anya, null, null, null));
        assertThat(bot.onCallback("cb", "au:A1:ok", from, 555L, null)).isTrue();
        verify(client).answerCallback("cb", null);
        assertThat(sentText()).contains("вы вошли на сайт как <b>Аня &lt;3</b>", "монтировать видео");
    }

    @Test
    void siteLoggedInCustomerGetsNotificationsText() {
        when(auth.decide(eq("A1"), eq("ok"), any())).thenReturn(step(Step.SITE_LOGGED_IN, tgOnly, null, null, null));
        bot.onCallback("cb", "au:A1:ok", from, 555L, null);
        assertThat(sentText()).contains("уведомления о роликах");
    }

    @Test
    void siteUseEmailExpiredAndCancelled() {
        when(auth.decide(eq("A1"), eq("have"), any())).thenReturn(step(Step.SITE_USE_EMAIL, null, null, null, null));
        when(auth.decide(eq("A2"), eq("ok"), any())).thenReturn(new BotStep(Step.EXPIRED, null, null, null, null, null));
        when(auth.decide(eq("A3"), eq("no"), any())).thenReturn(new BotStep(Step.CANCELLED, null, null, null, null, null));

        bot.onCallback("cb1", "au:A1:have", from, 555L, 1L);
        bot.onCallback("cb2", "au:A2:ok", from, 555L, 2L);
        bot.onCallback("cb3", "au:A3:no", from, 555L, 3L);

        verify(client).editMessage(eq(555L), eq(1L), org.mockito.ArgumentMatchers.contains("Telegram подтверждён"), isNull());
        verify(client).editMessage(eq(555L), eq(2L), org.mockito.ArgumentMatchers.contains("устарела"), isNull());
        verify(client).editMessage(eq(555L), eq(3L), org.mockito.ArgumentMatchers.contains("Вход отменён"), isNull());
    }

    @Test
    void foreignStepIsSilentForChat() {
        when(auth.decide(eq("A1"), eq("ok"), any())).thenReturn(new BotStep(Step.FOREIGN, null, null, null, null, null));

        assertThat(bot.onCallback("cb", "au:A1:ok", from, 555L, 3L)).isTrue();

        verify(client).answerCallback("cb", "Эта кнопка для другого аккаунта Telegram");
        verify(client, never()).editMessage(anyLong(), anyLong(), any(), any());
    }

    @Test
    void serviceRefusalIsShownInChat() {
        when(auth.decide(eq("A1"), eq("cr"), any()))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "Этот Telegram уже привязан <к другому>"));

        assertThat(bot.onCallback("cb", "au:A1:cr", from, 555L, 4L)).isTrue();

        verify(client).answerCallback("cb", null);
        verify(client).editMessage(eq(555L), eq(4L), eq("Этот Telegram уже привязан &lt;к другому&gt;"), isNull());
    }

    @Test
    void loginButtonStartsLogin() {
        when(auth.openFromBot(any(), isNull())).thenReturn(step(Step.LOGIN_LINK, anya, null, "https://x/l", null));

        assertThat(bot.onCallback("cb", TelegramAuthBot.LOGIN_CALLBACK, from, 555L, 9L)).isTrue();

        verify(client).answerCallback("cb", null);
        // ссылка для входа — новым сообщением, не правкой
        verify(client).sendMessage(eq(555L), anyString(), any(), isNull());
    }

    @Test
    void foreignAndBrokenCallbacks() {
        assertThat(bot.onCallback("cb", "j:123", from, 555L, null)).isFalse();
        verifyNoInteractions(client);

        assertThat(bot.onCallback("cb", "au:only-two", from, 555L, null)).isTrue();
        verify(client).answerCallback("cb", null);
        verifyNoInteractions(auth);
    }

    @Test
    void linkedEventForCreator() {
        bot.onLinked(new TelegramLinkedEvent(555L, "Аня", "anya@example.com", true));

        assertThat(sentText()).contains("вы вошли на сайт", "Аня", "(anya@example.com)", "смонтирую видео");
        assertThat(sentButtons()).containsExactly("📱 Открыть Offer|https://getoffer.now/app", "Бренд-аккаунты|ba:menu", "🔐 Войти в браузере|al");
    }

    @Test
    void linkedEventForCustomerWithoutEmail() {
        ReflectionTestUtils.setField(bot, "siteUrl", null);

        bot.onLinked(new TelegramLinkedEvent(555L, "Босс", null, false));

        assertThat(sentText()).contains("уведомления о новых роликах").doesNotContain("(");
        // без адреса сайта мини-приложение не открыть — обычная относительная ссылка
        assertThat(sentButtons()).contains("📱 Открыть Offer|/app");
    }

    @Test
    void telegramFailureIsNotThrown() {
        when(client.sendMessage(anyLong(), anyString(), any(), any()))
                .thenThrow(new TelegramClient.TelegramException(403, "Forbidden: bot was blocked by the user"));

        bot.onLinked(new TelegramLinkedEvent(555L, "Аня", "anya@example.com", true));

        verify(client).sendMessage(eq(555L), anyString(), any(), isNull());
    }
}
