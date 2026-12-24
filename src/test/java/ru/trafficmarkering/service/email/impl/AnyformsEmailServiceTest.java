package ru.trafficmarkering.service.email.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnyformsEmailServiceTest {

    private StubHttpServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new StubHttpServer();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    @DisplayName("Без URL или токена сервис не создаётся: молча уйти на NotiSend хуже")
    void requiresUrlAndToken() {
        assertThatThrownBy(() -> new AnyformsEmailService("", "token"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EMAIL_SERVICE_URL");
        assertThatThrownBy(() -> new AnyformsEmailService(null, "token")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AnyformsEmailService("http://x", " ")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AnyformsEmailService("http://x", null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Письмо уходит POST /api/v1/emails с токеном, id клиента и ключом идемпотентности")
    void sendsEmail() {
        server.reply(202, "{\"id\":\"e1\"}");
        AnyformsEmailService service = new AnyformsEmailService(server.url(), "secret");

        service.sendEmail("a@x.ru", "Код", "<b>123</b>");

        List<StubHttpServer.Recorded> requests = server.requests();
        assertThat(requests).hasSize(1);
        StubHttpServer.Recorded request = requests.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/v1/emails");
        assertThat(request.header("Authorization")).isEqualTo("Bearer secret");
        assertThat(request.header("X-Client-Id")).isEqualTo("traffic-markering-back");
        assertThat(request.header("Idempotency-Key")).isNotBlank();
        assertThat(request.body()).contains("\"type\":\"SYSTEM\"").contains("\"to\":\"a@x.ru\"")
                .contains("\"subject\":\"Код\"").contains("\"html\":\"<b>123</b>\"");
    }

    @Test
    void sensitiveEmailDoesNotReturnTheProviderBody() {
        server.reply(400, "secret-body");
        var service = new AnyformsEmailService(server.url(), "test-only");
        assertThatThrownBy(() -> service.sendSecurityEmail("ops@example.test", "Code", "secret-body"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("secret-body");
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    @DisplayName("5xx и 429 повторяются с тем же ключом идемпотентности, успех на третьей попытке")
    void retriesServerErrorsWithSameKey() {
        server.reply(503, "busy").reply(429, "slow").reply(200, "ok");
        AnyformsEmailService service = new AnyformsEmailService(server.url(), "secret");

        service.sendEmail("a@x.ru", "s", "h");

        List<StubHttpServer.Recorded> requests = server.requests();
        assertThat(requests).hasSize(3);
        assertThat(requests).extracting(r -> r.header("Idempotency-Key")).containsOnly(
                requests.get(0).header("Idempotency-Key"));
    }

    @Test
    @DisplayName("После трёх неудачных попыток — ошибка с последним статусом")
    void givesUpAfterThreeAttempts() {
        server.reply(500, "boom");
        AnyformsEmailService service = new AnyformsEmailService(server.url(), "secret");

        assertThatThrownBy(() -> service.sendEmail("a@x.ru", "s", "h"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Email-сервис вернул HTTP 500: boom");
        assertThat(server.requests()).hasSize(3);
    }

    @Test
    @DisplayName("4xx (кроме 429) не повторяется")
    void clientErrorNotRetried() {
        server.reply(400, "bad address");
        AnyformsEmailService service = new AnyformsEmailService(server.url(), "secret");

        assertThatThrownBy(() -> service.sendEmail("bad", "s", "h"))
                .hasMessage("Email-сервис вернул HTTP 400: bad address");
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    @DisplayName("Сервис недоступен: три попытки и ResourceAccessException")
    void connectionRefused() {
        String deadUrl = server.url();
        server.close();
        AnyformsEmailService service = new AnyformsEmailService(deadUrl, "secret");

        assertThatThrownBy(() -> service.sendEmail("a@x.ru", "s", "h"))
                .isInstanceOf(ResourceAccessException.class);
    }
}
