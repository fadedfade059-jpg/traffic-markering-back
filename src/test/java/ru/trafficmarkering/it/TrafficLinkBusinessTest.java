package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.admin.TrafficLinkService;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrafficLinkBusinessTest extends BusinessTest {

    private static final String LINKS = "/api/admin/traffic-links";
    private static final String VISIT = "/api/public/traffic-links/{code}/visit";

    @Autowired private TrafficLinkService traffic;

    @Test
    void onlyAdminsCanManageOrReadNamesAndStats() {
        String admin = staff(Role.ADMIN);
        String code = create(admin, "Канал " + UUID.randomUUID());
        getAs(null, LINKS).andExpect(status().isUnauthorized());
        for (String token : List.of(creator(), customer(), staff(Role.FINANCE_MANAGER), SERVICE_TOKEN)) {
            getAs(token, LINKS).andExpect(status().isForbidden());
            postAs(token, Map.of("name", "Закрыто"), LINKS).andExpect(status().isForbidden());
            patchAs(token, Map.of("enabled", false), LINKS + "/" + code).andExpect(status().isForbidden());
        }
        assertThat(find(superAdmin(), code, "").required("enabled").asBoolean()).isTrue();
    }

    @Test
    void normalizesNamesPreventsDuplicatesAndHandlesInvalidParameters() {
        String admin = staff(Role.ADMIN);
        String suffix = UUID.randomUUID().toString();
        String code = create(superAdmin(), "  Обзор\u00A0  " + suffix + "  ");
        assertThat(find(admin, code, "").required("name").asText()).isEqualTo("Обзор " + suffix);
        postAs(admin, Map.of("name", "ОБЗОР " + suffix), LINKS).andExpect(status().isConflict());
        for (String invalid : List.of(" \t ", "\u00a0", "\u200b", "abc\u0000", "x".repeat(101))) {
            postAs(admin, Map.of("name", invalid), LINKS).andExpect(status().isBadRequest());
        }
        postAs(admin, Map.of(), LINKS).andExpect(status().isBadRequest());
        getAs(admin, LINKS + "?days=0").andExpect(status().isBadRequest());
        getAs(admin, LINKS + "?days=366").andExpect(status().isBadRequest());
        patchAs(admin, Map.of(), LINKS + "/" + code).andExpect(status().isBadRequest());
        patchAs(admin, Map.of("enabled", true), LINKS + "/0000000000000000").andExpect(status().isNotFound());
    }

    @Test
    void countsPublicOpensOncePerEventBySourceAndRetainsHistoryAcrossPause() {
        String admin = staff(Role.ADMIN);
        String first = create(admin, "Telegram " + UUID.randomUUID());
        String second = create(superAdmin(), "YouTube " + UUID.randomUUID());
        assertThat(first).isNotEqualTo(second);
        UUID sentTwice = UUID.randomUUID();
        visit(first, sentTwice);
        visit(first, sentTwice);
        visit(second, UUID.randomUUID());
        visit(first, UUID.randomUUID());
        patchAs(superAdmin(), Map.of("enabled", false), LINKS + "/" + first).andExpect(status().isNoContent());
        visit(first, UUID.randomUUID());

        JsonNode paused = find(admin, first, "?days=1");
        assertThat(paused.required("enabled").asBoolean()).isFalse();
        assertThat(paused.required("totalVisits").asLong()).isEqualTo(2);
        assertThat(paused.required("periodVisits").asLong()).isEqualTo(2);
        assertThat(find(admin, second, "").required("totalVisits").asLong()).isEqualTo(1);

        patchAs(admin, Map.of("enabled", true), LINKS + "/" + first).andExpect(status().isNoContent());
        visit(first, UUID.randomUUID());
        assertThat(find(admin, first, "").required("totalVisits").asLong()).isEqualTo(3);
    }

    @Test
    void visitIsSilentForUnknownCodesAndSkipsPreviewsAndPrefetches() {
        String admin = staff(Role.ADMIN);
        String code = create(admin, "Превью " + UUID.randomUUID());
        visit("0000000000000000", UUID.randomUUID());
        visit("bad", UUID.randomUUID());
        postAs(null, Map.of(), VISIT, code).andExpect(status().isBadRequest());
        for (var header : Map.of("User-Agent", "TelegramBot (like TwitterBot)", "Sec-Purpose", "prefetch",
                "Purpose", "preview").entrySet()) {
            call(post(VISIT, code).header(header.getKey(), header.getValue()), null, Map.of("eventId", UUID.randomUUID()))
                    .andExpect(status().isNoContent());
        }
        assertThat(find(admin, code, "").required("totalVisits").asLong()).isZero();
        call(post(VISIT, code).header("User-Agent", "Mozilla/5.0 Telegram-Android"), null,
                Map.of("eventId", UUID.randomUUID())).andExpect(status().isNoContent());
        assertThat(find(admin, code, "").required("totalVisits").asLong()).isEqualTo(1);
    }

    @Test
    void visitReceiptOnlyConfirmsPersistedClicks() {
        String admin = superAdmin();
        String code = create(admin, "Подтверждение " + UUID.randomUUID());
        var body = Map.of("eventId", UUID.randomUUID());
        call(post(VISIT, code).header("Purpose", "preview"), null, body)
                .andExpect(status().isNoContent(), header().string("X-Offer-Visit", "ignored"));
        postAs(null, body, VISIT, code)
                .andExpect(status().isNoContent(), header().string("X-Offer-Visit", "accepted"));
        postAs(null, body, VISIT, code)
                .andExpect(status().isNoContent(), header().string("X-Offer-Visit", "accepted"));
        String other = create(admin, "Другая ссылка " + UUID.randomUUID());
        postAs(null, body, VISIT, other)
                .andExpect(status().isNoContent(), header().string("X-Offer-Visit", "ignored"));
        assertThat(find(admin, other, "").required("totalVisits").asLong()).isZero();
        patchAs(admin, Map.of("enabled", false), LINKS + "/" + code).andExpect(status().isNoContent());
        for (String skipped : List.of(code, "unknown", "0000000000000000")) {
            postAs(null, Map.of("eventId", UUID.randomUUID()), VISIT, skipped)
                    .andExpect(status().isNoContent(), header().string("X-Offer-Visit", "ignored"));
        }
        assertThat(find(admin, code, "").required("totalVisits").asLong()).isOne();
    }

    @Test
    void rollingWindowExcludesOldVisitsAndDigestUsesHalfOpenInterval() {
        String admin = staff(Role.ADMIN);
        String code = create(admin, "Архив " + UUID.randomUUID());
        Instant from = Instant.parse("2001-01-01T21:00:00Z");
        Instant to = from.plusSeconds(86400);
        long before = traffic.countVisits(from, to);
        for (Instant at : List.of(from.minusSeconds(1), from, to.minusSeconds(1), to)) {
            jdbc.update("INSERT INTO traffic_visit (event_id, code, visited_at) VALUES (?, ?, ?)",
                    UUID.randomUUID(), code, Timestamp.from(at));
        }
        visit(code, UUID.randomUUID());
        JsonNode week = find(admin, code, "?days=7");
        assertThat(week.required("totalVisits").asLong()).isEqualTo(5);
        assertThat(week.required("periodVisits").asLong()).isEqualTo(1);
        assertThat(find(admin, code, "").required("periodVisits").asLong()).isEqualTo(5);
        assertThat(traffic.countVisits(from, to) - before).isEqualTo(2);
    }

    private String create(String token, String name) {
        JsonNode created = read(postAs(token, Map.of("name", name), LINKS).andExpect(status().isCreated()));
        assertThat(created.required("code").asText()).matches("[A-Za-z0-9_-]{16}");
        assertThat(created.required("totalVisits").asLong()).isZero();
        assertThat(created.required("periodVisits").asLong()).isZero();
        return created.required("code").asText();
    }

    private void visit(String code, UUID eventId) {
        Resp response = postAs(null, Map.of("eventId", eventId), VISIT, code).andExpect(status().isNoContent());
        assertThat(response.body()).isEmpty();
    }

    private JsonNode find(String token, String code, String query) {
        for (JsonNode item : read(getAs(token, LINKS + query).andExpect(status().isOk()))) {
            if (item.required("code").asText().equals(code)) {
                return item;
            }
        }
        throw new AssertionError("Ссылка не найдена в статистике");
    }
}
