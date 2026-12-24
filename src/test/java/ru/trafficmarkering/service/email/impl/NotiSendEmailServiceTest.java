package ru.trafficmarkering.service.email.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.lang.reflect.Field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotiSendEmailServiceTest {

    private StubHttpServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new StubHttpServer();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    /** Адрес NotiSend зашит в сервис — в тесте клиент подменяется на локальный, в сеть ничего не уходит */
    private NotiSendEmailService service(String apiKey) throws Exception {
        NotiSendEmailService service = new NotiSendEmailService(apiKey, "noreply@offer.ru", "Offer");
        Field field = NotiSendEmailService.class.getDeclaredField("restClient");
        field.setAccessible(true);
        field.set(service, RestClient.builder().baseUrl(server.url() + "/v1").build());
        return service;
    }

    @Test
    @DisplayName("Без ключа письмо не отправляется и не падает")
    void noApiKeyOnlyLogs() throws Exception {
        service("").sendEmail("a@x.ru", "s", "h");
        service(null).sendEmail("a@x.ru", "s", "h");

        assertThat(server.requests()).isEmpty();
    }

    @Test
    void sensitiveEmailRequiresDeliveryAndNeverReturnsTheProviderBody() throws Exception {
        NotiSendEmailService disabled = service("");
        assertThatThrownBy(() -> disabled.sendSecurityEmail("ops@example.test", "Code", "secret-body"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("secret-body");
        assertThat(server.requests()).isEmpty();
        server.reply(422, "secret-body");
        NotiSendEmailService enabled = service("test-only");
        assertThatThrownBy(() -> enabled.sendSecurityEmail("ops@example.test", "Code", "secret-body"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("secret-body");
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    @DisplayName("Письмо уходит с ключом и полями from_email/from_name")
    void sendsEmail() throws Exception {
        server.reply(201, "{\"id\":1}");

        service("key-1").sendEmail("a@x.ru", "Код входа", "<p>1</p>");

        StubHttpServer.Recorded request = server.requests().get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/email/messages");
        assertThat(request.header("Authorization")).isEqualTo("Bearer key-1");
        assertThat(request.body()).contains("\"from_email\":\"noreply@offer.ru\"")
                .contains("\"from_name\":\"Offer\"")
                .contains("\"to\":\"a@x.ru\"")
                .contains("\"subject\":\"Код входа\"")
                .contains("\"html\":\"<p>1</p>\"");
    }

    @Test
    @DisplayName("Отказ NotiSend — ошибка со статусом и телом, без повторов")
    void rejectedThrows() throws Exception {
        server.reply(422, "{\"error\":\"bad to\"}");
        NotiSendEmailService service = service("key-1");

        assertThatThrownBy(() -> service.sendEmail("bad", "s", "h"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("NotiSend вернул HTTP 422: {\"error\":\"bad to\"}");
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    @DisplayName("Ответ 3xx тоже считается отказом")
    void redirectIsFailure() throws Exception {
        server.reply(304, "");
        NotiSendEmailService service = service("key-1");

        assertThatThrownBy(() -> service.sendEmail("a@x.ru", "s", "h")).hasMessageStartingWith("NotiSend вернул HTTP 304");
    }
}
