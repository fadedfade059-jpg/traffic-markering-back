package ru.trafficmarkering.service.auth.telegram;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.it.BusinessTest;
import ru.trafficmarkering.model.auth.TelegramAuth;
import ru.trafficmarkering.model.auth.TelegramAuthOrigin;
import ru.trafficmarkering.model.auth.TelegramAuthStatus;
import ru.trafficmarkering.repository.TelegramAuthRepository;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Регистрируемся как в боте, без сетевого обращения к Telegram. */
class SiteAttributionTest extends BusinessTest {

    @Autowired private TelegramAuthRepository attempts;
    @Autowired private TelegramAuthService telegram;

    private static final String POLL = "/api/auth/telegram/poll";

    @Test
    void consentAfterOpeningTelegramReachesTheSameRegistrationAndOnlyOnce() {
        UUID click = visit();
        var attempt = siteAttempt(null);
        var tg = newUser();
        telegram.openFromSite(attempt.id(), tg);
        assertThat(poll(Map.of("secret", attempt.secret(), "trafficEventId", click))).isEqualTo("PENDING");
        // Старое окно без выбора и отсутствующий в базе переход не стирают согласие.
        assertThat(poll(Map.of("secret", attempt.secret()))).isEqualTo("PENDING");
        assertThat(poll(Map.of("secret", attempt.secret(), "trafficEventId", UUID.randomUUID())))
                .isEqualTo("PENDING");
        assertThat(stored(attempt)).isEqualTo(click);
        telegram.decide(attempt.id(), "cr", tg);
        assertThat(stored(attempt)).isNull();
        assertThat(poll(Map.of("secret", attempt.secret(), "trafficEventId", visit()))).isEqualTo("DONE");
        assertThat(poll(Map.of("secret", attempt.secret()))).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForList("""
                SELECT r.event_id FROM traffic_registration r JOIN users u ON u.id = r.user_id
                WHERE u.username = ? AND r.via_telegram
                """, UUID.class, "tg:" + tg.id())).containsExactly(click);
    }

    @Test
    void refusalWinsAndConfirmedAccountsAreNeverRetaggedByPolling() {
        UUID click = visit();
        var attempt = siteAttempt(click);
        var tg = newUser();
        telegram.openFromSite(attempt.id(), tg);
        assertThat(poll(Map.of("secret", attempt.secret(), "trafficEventId", click, "trafficDeclined", true)))
                .isEqualTo("PENDING");
        assertThat(stored(attempt)).isNull();
        telegram.decide(attempt.id(), "cu", tg);
        assertThat(poll(Map.of("secret", attempt.secret(), "trafficEventId", click))).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT registration_consumed FROM traffic_visit WHERE event_id=?",
                Boolean.class, click)).isFalse();
    }

    @Test
    void browserCannotReplaceTheChoiceMadeInsideTheBot() {
        UUID click = visit();
        var attempt = attempt(TelegramAuthOrigin.BOT, click);
        assertThat(poll(Map.of("secret", attempt.secret(), "trafficDeclined", true))).isEqualTo("PENDING");
        assertThat(stored(attempt)).isEqualTo(click);
    }

    private record Attempt(String id, String secret) {}

    private Attempt siteAttempt(UUID click) {
        return attempt(TelegramAuthOrigin.SITE, click);
    }

    private Attempt attempt(TelegramAuthOrigin origin, UUID click) {
        var id = UUID.randomUUID().toString().replace("-", "");
        var secret = UUID.randomUUID().toString();
        attempts.save(TelegramAuth.builder().id(id).secretHash(TelegramAuthService.hash(secret))
                .origin(origin).status(TelegramAuthStatus.PENDING).trafficEventId(click)
                .createdAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).build());
        return new Attempt(id, secret);
    }

    private UUID stored(Attempt attempt) {
        return attempts.findById(attempt.id()).orElseThrow().getTrafficEventId();
    }

    private static TelegramAuthService.TgUser newUser() {
        return new TelegramAuthService.TgUser(ThreadLocalRandom.current().nextLong(30_000_000_000L, 39_000_000_000L),
                null, "Гость", null);
    }

    private String poll(Map<String, Object> body) {
        return postAs(null, body, POLL).andExpect(status().isOk()).json().required("status").asText();
    }

    private UUID visit() {
        UUID id = UUID.randomUUID();
        String code = postAs(superAdmin(), Map.of("name", "Telegram " + id), "/api/admin/traffic-links")
                .andExpect(status().isCreated()).json().required("code").asText();
        postAs(null, Map.of("eventId", id), "/api/public/traffic-links/{code}/visit", code)
                .andExpect(status().isNoContent(), header().string("X-Offer-Visit", "accepted"));
        return id;
    }
}
