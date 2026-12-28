package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.service.auth.telegram.TelegramAuthService;
import ru.trafficmarkering.service.auth.telegram.TelegramInitData;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrafficRegistrationBusinessTest extends BusinessTest {

    @Autowired private TelegramAuthService telegram;

    @Test
    void emailCountsAfterVerificationOnceAndOnlyForOneAccount() {
        UUID eventId = visit();
        String email = uniqueEmail("landing");
        request(email, eventId.toString());
        assertThat(attribution(email)).isEmpty();
        verifyEmail(email);
        assertThat(attribution(email)).containsExactly(eventId);
        assertThat(jdbc.queryForObject("""
                SELECT r.role = 'CREATOR' AND NOT r.via_telegram AND r.registered_at = u.verified_at AND u.pending_traffic_event_id IS NULL
                FROM traffic_registration r JOIN users u ON u.id = r.user_id WHERE r.event_id = ?
                """, Boolean.class, eventId)).isTrue();

        String other = uniqueEmail("reused");
        request(other, eventId.toString());
        verifyEmail(other);
        assertThat(attribution(other)).isEmpty();
        login(email);
        assertThat(attribution(email)).containsExactly(eventId);
    }

    @Test
    void revocationClearsParallelSignupAttemptsWithoutReleasingTheClickForReuse() {
        UUID eventId = visit();
        String registered = uniqueEmail("registered");
        String pending = uniqueEmail("pending");
        request(registered, eventId.toString());
        request(pending, eventId.toString());
        var tg = new TelegramAuthService.TgUser(ThreadLocalRandom.current().nextLong(20_000_000_000L, 29_000_000_000L),
                null, "Гость", null);
        var attempt = telegram.openFromBot(tg, null, eventId);
        verifyEmail(registered);
        assertThat(attribution(registered)).containsExactly(eventId);
        deleteAs(login(registered), "/api/profile/source-analytics").andExpect(status().isNoContent());
        assertThat(attribution(registered)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT registration_consumed FROM traffic_visit WHERE event_id = ?",
                Boolean.class, eventId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT pending_traffic_event_id FROM users WHERE username = ?",
                UUID.class, pending)).isNull();
        assertThat(jdbc.queryForObject("SELECT traffic_event_id FROM telegram_auth WHERE id = ?",
                UUID.class, attempt.authId())).isNull();
        verifyEmail(pending);
        assertThat(attribution(pending)).isEmpty();
        assertThat(telegram.decide(attempt.authId(), "cu", tg).step()).isEqualTo(TelegramAuthService.Step.LOGIN_LINK);
        assertThat(attribution("tg:" + tg.id())).isEmpty();

        String replayed = uniqueEmail("replayed");
        request(replayed, eventId.toString());
        verifyEmail(replayed);
        assertThat(attribution(replayed)).isEmpty();
    }

    @Test
    void invalidUnknownAndOutOfWindowClicksDoNotBreakRegistration() {
        UUID expired = visit();
        UUID future = visit();
        jdbc.update("UPDATE traffic_visit SET visited_at = now() - INTERVAL '31 days' WHERE event_id = ?", expired);
        jdbc.update("UPDATE traffic_visit SET visited_at = now() + INTERVAL '1 day' WHERE event_id = ?", future);

        for (String id : List.of("bad", "x".repeat(36), UUID.randomUUID().toString(), expired.toString(), future.toString())) {
            String email = uniqueEmail("invalid");
            request(email, id);
            verifyEmail(email);
            assertThat(attribution(email)).isEmpty();
        }
    }

    @Test
    void miniAppAttributesOnlyTheNewAccountAndPreservesItsOriginalRoleOnLogin() {
        UUID first = visit();
        UUID second = visit();
        long telegramId = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        var launch = new TelegramInitData.Launch(new TelegramAuthService.TgUser(telegramId, null, "Анна", null), null);

        assertThat(telegram.webApp(launch, null, null, first.toString()).status()).isEqualTo("NEED_ACCOUNT");
        assertThat(attribution("tg:" + telegramId)).isEmpty();
        assertThat(telegram.webApp(launch, "cu", null, first.toString()).status()).isEqualTo("DONE");
        assertThat(telegram.webApp(launch, "cr", null, second.toString()).status()).isEqualTo("DONE");
        assertThat(attribution("tg:" + telegramId)).containsExactly(first);
        assertThat(jdbc.queryForObject("SELECT role FROM traffic_registration WHERE via_telegram AND event_id = ?", String.class, first))
                .isEqualTo("CUSTOMER");
        String source = jdbc.queryForObject("SELECT code FROM traffic_visit WHERE event_id = ?", String.class, first);
        for (var link : getAs(superAdmin(), "/api/admin/traffic-links").andExpect(status().isOk()).json()) {
            if (link.required("code").asText().equals(source)) {
                assertThat(link.required("funnel").required("telegramAdvertisers").asInt()).isOne();
                assertThat(link.required("funnel").required("telegramCreators").asInt()).isZero();
                return;
            }
        }
        throw new AssertionError("Нет ссылки Telegram");
    }

    @Test
    void directBotSignupCarriesSourceThroughRoleChoiceOnce() {
        UUID event = visit();
        long telegramId = ThreadLocalRandom.current().nextLong(10_000_000_000L, 19_000_000_000L);
        var tg = new TelegramAuthService.TgUser(telegramId, null, "Гость", null);
        var opened = telegram.openFromBot(tg, null, event);
        assertThat(opened.step()).isEqualTo(TelegramAuthService.Step.CHOOSE_ACCOUNT);
        assertThat(attribution("tg:" + telegramId)).isEmpty();
        assertThat(telegram.decide(opened.authId(), "cr", tg).step()).isEqualTo(TelegramAuthService.Step.LOGIN_LINK);
        assertThat(attribution("tg:" + telegramId)).containsExactly(event);
        assertThat(telegram.openFromBot(tg, null, visit()).step()).isEqualTo(TelegramAuthService.Step.LOGIN_LINK);
        assertThat(attribution("tg:" + telegramId)).containsExactly(event);
    }

    private UUID visit() {
        UUID id = UUID.randomUUID();
        String code = read(postAs(superAdmin(), Map.of("name", "Источник " + id), "/api/admin/traffic-links")
                .andExpect(status().isCreated())).required("code").asText();
        postAs(null, Map.of("eventId", id), "/api/public/traffic-links/{code}/visit", code)
                .andExpect(status().isNoContent());
        return id;
    }

    private void request(String email, String eventId) {
        postAs(null, Map.of("email", email, "name", "Креатор", "role", "CREATOR", "trafficEventId", eventId),
                "/api/auth/register").andExpect(status().isCreated());
    }

    private void verifyEmail(String email) {
        postAs(null, Map.of("email", email, "code", emails.lastCode(email)), "/api/auth/verify")
                .andExpect(status().isOk());
    }

    private List<UUID> attribution(String username) {
        return jdbc.queryForList("""
                SELECT r.event_id FROM traffic_registration r JOIN users u ON u.id = r.user_id WHERE u.username = ?
                """, UUID.class, username);
    }
}
