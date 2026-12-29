package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Отправка формы и подтверждение почты могут происходить в разных вкладках и браузерах. */
class EmailAttributionBusinessTest extends BusinessTest {

    @Test
    void consentAfterRequestingCodeCountsOnceAndLaterLoginCannotReassign() {
        String email = uniqueEmail("late");
        UUID first = visit();
        UUID later = visit();
        submit(email, "CREATOR", Map.of());
        confirm(email, Map.of("trafficEventId", first));
        assertSource(email, first);
        postAs(null, Map.of("email", email), "/api/auth/request-code").andExpect(status().isOk());
        confirm(email, Map.of("trafficEventId", later));
        assertSource(email, first);
        assertUnused(later);
    }

    @Test
    void firstConfirmationPrefersNewEligibleVisit() {
        String email = uniqueEmail("later");
        UUID old = visit();
        UUID recent = visit();
        submit(email, "CREATOR", Map.of("trafficEventId", old));
        confirm(email, Map.of("trafficEventId", recent));
        assertSource(email, recent);
        assertUnused(old);
    }

    @Test
    void repeatedRegistrationWithNoTagsKeepsBothAndUpdatesRole() {
        String email = uniqueEmail("retry");
        String partner = invite();
        UUID source = visit();
        submit(email, "CREATOR", Map.of("referralCode", partner, "trafficEventId", source));
        allowResend(email);
        submit(email, "CUSTOMER", Map.of());
        confirm(email, Map.of());
        assertPartner(email, partner, "CUSTOMER");
        assertSource(email, source);
        assertThat(jdbc.queryForObject("SELECT role FROM traffic_registration WHERE event_id = ?",
                String.class, source)).isEqualTo("CUSTOMER");
    }

    @Test
    void repeatedRegistrationCanReplaceBothTagsBeforeVerification() {
        String email = uniqueEmail("replace");
        UUID first = visit();
        UUID next = visit();
        String partner = invite();
        submit(email, "CUSTOMER", Map.of("referralCode", invite(), "trafficEventId", first));
        allowResend(email);
        submit(email, "CREATOR", Map.of("referralCode", partner, "trafficEventId", next));
        confirm(email, Map.of());
        assertPartner(email, partner, "CREATOR");
        assertSource(email, next);
        assertUnused(first);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown", "malformed", "expired", "consumed", "future"})
    void unusableVisitAtEitherStepDoesNotEraseSavedSource(String reason) {
        String invalid = invalidVisit(reason);
        String partner = invite();
        for (boolean repeatForm : new boolean[]{true, false}) {
            String email = uniqueEmail("fallback");
            UUID valid = visit();
            submit(email, "CREATOR", Map.of("trafficEventId", valid, "referralCode", partner));
            if (repeatForm) {
                allowResend(email);
                submit(email, "CREATOR", Map.of("trafficEventId", invalid, "referralCode", "UNKNOWN"));
            }
            confirm(email, repeatForm ? Map.of() : Map.of("trafficEventId", invalid));
            assertPartner(email, partner, "CREATOR");
            assertSource(email, valid);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitDeclineOverridesBothVisitsAndPreservesPartner(boolean declineOnForm) {
        String email = uniqueEmail("decline");
        String partner = invite();
        UUID old = visit();
        UUID recent = visit();
        submit(email, "CREATOR", Map.of("referralCode", partner, "trafficEventId", old));
        Map<String, Object> decline = Map.of("trafficDeclined", true, "trafficEventId", recent);
        if (declineOnForm) {
            allowResend(email);
            submit(email, "CREATOR", decline);
        }
        confirm(email, declineOnForm ? Map.of() : decline);
        assertPartner(email, partner, "CREATOR");
        assertSource(email, null);
        assertUnused(old);
        assertUnused(recent);
    }

    @Test
    void loginWithConsentCannotAddSourceToPreviouslyUntrackedAccount() {
        String email = uniqueEmail("existing");
        submit(email, "CREATOR", Map.of());
        confirm(email, Map.of());
        UUID event = visit();
        postAs(null, Map.of("email", email), "/api/auth/request-code").andExpect(status().isOk());
        confirm(email, Map.of("trafficEventId", event));
        assertSource(email, null);
        assertUnused(event);
    }

    private String invalidVisit(String reason) {
        if (reason.equals("unknown")) return UUID.randomUUID().toString();
        if (reason.equals("malformed")) return "bad";
        UUID event = visit();
        switch (reason) {
            case "expired" -> jdbc.update("UPDATE traffic_visit SET visited_at = now() - interval '31 days' WHERE event_id = ?", event);
            case "future" -> jdbc.update("UPDATE traffic_visit SET visited_at = now() + interval '1 day' WHERE event_id = ?", event);
            case "consumed" -> jdbc.update("UPDATE traffic_visit SET registration_consumed = true WHERE event_id = ?", event);
            default -> throw new IllegalArgumentException(reason);
        }
        return event.toString();
    }

    private UUID visit() {
        UUID id = UUID.randomUUID();
        String code = postAs(superAdmin(), Map.of("name", "Источник " + id), "/api/admin/traffic-links")
                .andExpect(status().isCreated()).json().required("code").asText();
        postAs(null, Map.of("eventId", id), "/api/public/traffic-links/{code}/visit", code)
                .andExpect(status().isNoContent());
        return id;
    }

    private String invite() {
        return postAs(creator(), null, "/api/partner").andExpect(status().isOk()).json().required("code").asText();
    }

    private void allowResend(String email) {
        jdbc.update("UPDATE login_code SET created_at = now() - interval '40 seconds' WHERE email = ?", email);
    }

    private void submit(String email, String role, Map<String, Object> tags) {
        var body = new HashMap<>(tags);
        body.put("email", email);
        body.put("name", "Участник");
        body.put("role", role);
        postAs(null, body, "/api/auth/register").andExpect(status().isCreated());
    }

    private void confirm(String email, Map<String, Object> tags) {
        var body = new HashMap<>(tags);
        body.put("email", email);
        body.put("code", emails.lastCode(email));
        postAs(null, body, "/api/auth/verify").andExpect(status().isOk());
    }

    private void assertPartner(String email, String code, String role) {
        assertThat(jdbc.queryForObject("""
                SELECT p.code = ? AND u.referred_role = ? FROM users u JOIN partner p ON p.id = u.referred_by
                WHERE u.username = ?
                """, Boolean.class, code, role, email)).isTrue();
    }

    private void assertSource(String email, UUID event) {
        assertThat(jdbc.queryForObject("""
                SELECT r.event_id FROM users u LEFT JOIN traffic_registration r ON r.user_id = u.id
                WHERE u.username = ? AND u.verified_at IS NOT NULL AND u.pending_traffic_event_id IS NULL
                """, UUID.class, email)).isEqualTo(event);
    }

    private void assertUnused(UUID event) {
        assertThat(jdbc.queryForObject("SELECT registration_consumed FROM traffic_visit WHERE event_id = ?",
                Boolean.class, event)).isFalse();
    }
}
