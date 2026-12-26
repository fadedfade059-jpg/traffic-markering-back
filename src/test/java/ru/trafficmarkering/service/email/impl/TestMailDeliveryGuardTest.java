package ru.trafficmarkering.service.email.impl;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.email.EmailService;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class TestMailDeliveryGuardTest {
    private static final String INTERNAL = "http://anyforms-email-service.railway.internal:8080";
    private static final String ALLOWED = "qa@example.test";

    // Replace the transport before any call. Unexpected requests fail in-process.
    private MockRestServiceServer restrict(EmailService target, String allowlist) {
        var env = new MockEnvironment().withProperty("offer.delivery.test-emails", allowlist);
        env.setActiveProfiles("offer-test");
        ReflectionTestUtils.setField(target, "guard", new DeliveryGuard(env));
        var builder = RestClient.builder().baseUrl(INTERNAL);
        var server = MockRestServiceServer.bindTo(builder).build();
        ReflectionTestUtils.setField(target, "restClient", builder.build());
        return server;
    }

    @Test void onlyOneApprovedAddressCanReachInternalTransport() {
        var client = new AnyformsEmailService(INTERNAL, "fixture");
        var server = restrict(client, ALLOWED);
        server.expect(requestTo(INTERNAL + "/api/v1/emails"))
                .andExpect(content().json("{\"to\":\"qa@example.test\"}"))
                .andRespond(withStatus(HttpStatus.ACCEPTED).body("response-must-stay-private"));
        for (String to : List.of("other@example.test", ALLOWED + ",other@example.test",
                ALLOWED + "\r\nBcc:other@example.test", ALLOWED + ".invalid")) {
            assertThatThrownBy(() -> client.sendEmail(to, "QA", "private-body"))
                    .isInstanceOf(DeliveryGuard.Blocked.class)
                    .hasMessageNotContaining("private-body").hasMessageNotContaining(to);
        }
        client.sendEmail(ALLOWED, "QA", "fixture");
        server.verify();
    }

    @Test void externalEndpointsAndAuthorityConfusionNeverReceiveRequests() {
        for (String url : List.of("https://example.test", INTERNAL + "@example.test",
                "https://other@anyforms-email-service.railway.internal",
                "https://anyforms-email-service.railway.internal.example.test", INTERNAL + "/proxy", INTERNAL + "?target=a")) {
            var client = new AnyformsEmailService(url, "fixture");
            var server = restrict(client, ALLOWED);
            assertThatThrownBy(() -> client.sendEmail(ALLOWED, "QA", "fixture"))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(url);
            server.verify();
        }
    }

    @Test void missingOrAmbiguousListRejectsAll() {
        for (String csv : List.of("", ALLOWED + ",*", ALLOWED + ",")) {
            var client = new AnyformsEmailService(INTERNAL, "fixture");
            var server = restrict(client, csv);
            assertThatThrownBy(() -> client.sendEmail(ALLOWED, "QA", "fixture"))
                    .isInstanceOf(DeliveryGuard.Blocked.class);
            server.verify();
        }
    }

    @Test void redirectAndUnknownAckAreNeverReportedAsSuccessOrReplayed() {
        var client = new AnyformsEmailService(INTERNAL, "fixture");
        var server = restrict(client, ALLOWED);
        server.expect(requestTo(INTERNAL + "/api/v1/emails"))
                .andRespond(withStatus(HttpStatus.TEMPORARY_REDIRECT)
                        .header("Location", "https://example.test").body("private-response"));
        server.expect(requestTo(INTERNAL + "/api/v1/emails"))
                .andRespond(withException(new IOException("private-connection-details")));
        assertThatThrownBy(() -> client.sendEmail(ALLOWED, "QA", "fixture"))
                .hasMessageContaining("307").hasMessageNotContaining("private-response");
        assertThatThrownBy(() -> client.sendEmail(ALLOWED, "QA", "fixture"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("private-connection-details")
                .hasNoCause();
        server.verify();
    }

    @Test void missingRemoteFlagCannotEnableExternalFallbackEvenWithApprovedAddress() {
        for (String apiKey : List.of("", "fixture")) {
            var client = new NotiSendEmailService(apiKey, "sender@example.test", "Fixture");
            var server = restrict(client, ALLOWED);
            for (String to : List.of(ALLOWED, "other@example.test")) {
                assertThatThrownBy(() -> client.sendEmail(to, "QA", "private-body"))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageNotContaining(to).hasMessageNotContaining("private-body");
            }
            server.verify();
        }
    }
}
