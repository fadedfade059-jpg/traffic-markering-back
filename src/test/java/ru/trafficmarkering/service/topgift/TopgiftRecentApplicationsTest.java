package ru.trafficmarkering.service.topgift;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.it.BusinessTest;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@TestPropertySource(properties = {
        "TOPGIFT_CAMPAIGN_IDS=35cf980e-5976-4617-948e-ed859bb63163,eda2dec7-b381-4401-bc1a-0b7199219527",
        "TOPGIFT_BRIDGE_KEY=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
})
class TopgiftRecentApplicationsTest extends BusinessTest {

    @Autowired private TopgiftRecentApplications importer;
    @Autowired private TopgiftRegistry registry;
    private static final UUID OFFER = UUID.fromString("35cf980e-5976-4617-948e-ed859bb63163");

    @Test
    void includesSubmittedAndRejectedOnlyInOpenWeekEvenAfterRepeatedStartup() {
        long user = jdbc.queryForObject("""
                insert into users (username, name, role, created_at) values (?, 'Тест', 'CREATOR', now()) returning id
                """, Long.class, uniqueEmail("topgift"));
        jdbc.update("""
                insert into campaign (id, public_id, customer_id, title, description, rate_per_thousand_kopecks,
                                      budget_kopecks, status, created_at, updated_at)
                values (?, 'TG_SEED', ?, 'Реклама', 'Баннер', 100, 1000000, 'ACTIVE', now(), now())
                """, OFFER, user);
        application(user, "PENDING", "910001", 5);
        application(user, "REJECTED", "910002", 1);
        application(user, "APPROVED", "910003", 9);
        application(user, "IN_PROGRESS", "910004", 2);
        application(user, "COMPLETED", "910005", null);
        importer.importRecent();
        importer.importRecent();
        assertThat(jdbc.queryForList("""
                SELECT publication_id FROM topgift_publication WHERE publication_id LIKE '91000_'
                """, String.class)).containsExactlyInAnyOrder("910001", "910002", "910005");
        assertThatThrownBy(() -> registry.check(OFFER, url("910002"), Instant.now().minusSeconds(1)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
    }

    private void application(long user, String status, String id, Integer age) {
        jdbc.update("""
                insert into application (id, public_id, campaign_id, creator_id, platform, video_url, video_key,
                                         status, created_at, updated_at, submitted_at, video_published_at)
                values (?, ?, ?, ?, 'TIKTOK', ?, ?, ?, now(), now(), now(), now() - ? * interval '1 day')
                """, UUID.randomUUID(), "TG" + id, OFFER, user, url(id), "TIKTOK:" + id, status, age);
    }

    private static String url(String id) {
        return "https://tiktok.com/@author/video/" + id;
    }

    @Test
    void publicationWindowIsInclusiveAndIndependentOfCalendarDays() {
        Instant now = Instant.parse("2026-12-19T23:59:59Z");
        Instant boundary = now.minus(Duration.ofHours(168));
        assertThat(TopgiftRegistry.eligible(boundary, now)).isTrue();
        assertThat(TopgiftRegistry.eligible(boundary.minusNanos(1), now)).isFalse();
        assertThat(TopgiftRegistry.eligible(now, now)).isTrue();
        assertThat(TopgiftRegistry.eligible(now.plusNanos(1), now)).isFalse();
        assertThat(TopgiftRegistry.eligible(null, now)).isFalse();
    }

    @Test
    void emptySettingsAreDisabledAndMissingCredentialsCannotEnableCampaigns() {
        assertThat(new TopgiftSettings(Set.of(), "").authorized("")).isFalse();
        assertThat(new TopgiftSettings(Set.of(), "b".repeat(64)).authorized("b".repeat(64))).isFalse();
        assertThatThrownBy(() -> new TopgiftSettings(Set.of(OFFER), "")).isInstanceOf(IllegalStateException.class);
    }
}
