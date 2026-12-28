package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.service.topgift.TopgiftRegistry;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = {
        "TOPGIFT_CAMPAIGN_IDS=35cf980e-5976-4617-948e-ed859bb63163,eda2dec7-b381-4401-bc1a-0b7199219527",
        "TOPGIFT_BRIDGE_KEY=" + TopgiftRegistryBusinessTest.KEY
})
class TopgiftRegistryBusinessTest extends BusinessTest {

    static final String KEY = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final UUID OFFER = UUID.fromString("35cf980e-5976-4617-948e-ed859bb63163");
    private static final UUID SECOND_OFFER = UUID.fromString("eda2dec7-b381-4401-bc1a-0b7199219527");
    private static final String CHECK = "/api/integrations/topgift/check";
    private static final String CLAIM = "/api/integrations/topgift/claim";
    private static final String HEADER = "X-Topgift-Key";

    @Autowired private TopgiftRegistry registry;
    @Autowired private TransactionTemplate tx;

    @Test
    void botRequiresItsOwnKeyEvenForAServiceAccount() {
        var request = request(tiktok());
        for (String endpoint : List.of(CHECK, CLAIM)) {
            postAs(null, request, endpoint).andExpect(status().isUnauthorized());
            postAs(SERVICE_TOKEN, request, endpoint).andExpect(status().isUnauthorized());
            call(post(endpoint).header(HEADER, "b".repeat(64)), null, request)
                    .andExpect(status().isUnauthorized());
        }
        bot(CHECK, request).andExpect(status().isOk(), jsonPath("$.status").value("AVAILABLE"));
    }

    @Test
    void draftsAndOtherCampaignsDoNotReserveThePostButBotSubmissionBlocksAllTopgiftOffers() {
        Post clip = tiktok();
        registry.check(OFFER, clip.url(), clip.publishedAt());
        registry.claim(UUID.randomUUID(), UUID.randomUUID(), clip.url(), clip.publishedAt());
        var request = request(clip);
        bot(CHECK, request).andExpect(status().isOk(), jsonPath("$.status").value("AVAILABLE"));
        bot(CLAIM, request).andExpect(status().isOk(), jsonPath("$.status").value("CLAIMED"));

        assertCheckRejected(409, OFFER, clip.url() + "?share=1", clip.publishedAt());
        assertThat(offerClaim(SECOND_OFFER, clip)).isEqualTo(409);
        assertThat(offerClaim(UUID.randomUUID(), clip)).isEqualTo(200);
    }

    @Test
    void offerRollbackReleasesThePostAndCommittedOfferBlocksBothBotEndpoints() {
        Post clip = tiktok();
        tx.executeWithoutResult(transaction -> {
            registry.claim(OFFER, UUID.randomUUID(), clip.url(), clip.publishedAt());
            transaction.setRollbackOnly();
        });
        var request = request(clip);
        bot(CHECK, request).andExpect(status().isOk(), jsonPath("$.status").value("AVAILABLE"));
        assertThat(offerClaim(OFFER, clip)).isEqualTo(200);
        for (String endpoint : List.of(CHECK, CLAIM)) {
            bot(endpoint, request).andExpect(status().isConflict(), jsonPath("$.status").value("DUPLICATE"));
        }
    }

    @Test
    void groupConflictLeavesNoPartialReservation() {
        Post free = new Post("INSTAGRAM", "Az_7-b", published());
        Post taken = tiktok();
        assertThat(offerClaim(OFFER, taken)).isEqualTo(200);
        var group = request(free, taken);
        bot(CLAIM, group).andExpect(status().isConflict(), jsonPath("$.status").value("DUPLICATE"));
        // Повтор после обрыва связи не должен найти частично сохранённый запрос и вернуть успех.
        bot(CLAIM, group).andExpect(status().isConflict(), jsonPath("$.status").value("DUPLICATE"));
        bot(CLAIM, request(free)).andExpect(status().isOk(), jsonPath("$.status").value("CLAIMED"));
        assertCheckRejected(409, OFFER, "https://instagram.com/reels/Az_7-b/", free.publishedAt());
        registry.check(OFFER, "https://instagram.com/reel/az_7-b/", free.publishedAt());
    }

    @Test
    void concurrentRetriesAreIdempotentButNeverAllowRequestIdReuseForAnotherPost() throws Exception {
        Post one = tiktok();
        Post two = new Post("YOUTUBE_SHORTS", "aBcD_eF-gH1", published());
        var request = request(one, two);
        assertThat(race(() -> bot(CLAIM, request).status(), () -> bot(CLAIM, request).status()))
                .containsExactly(200, 200);
        bot(CLAIM, request).andExpect(status().isOk(), jsonPath("$.status").value("CLAIMED"));
        bot(CLAIM, Map.of("requestId", request.get("requestId"), "posts", List.of(two, one)))
                .andExpect(status().isOk(), jsonPath("$.status").value("CLAIMED"));
        bot(CLAIM, Map.of("requestId", request.get("requestId"), "posts", List.of(one)))
                .andExpect(status().isConflict(), jsonPath("$.status").value("REQUEST_MISMATCH"));
        bot(CLAIM, request(one)).andExpect(status().isConflict(), jsonPath("$.status").value("DUPLICATE"));
        assertCheckRejected(409, OFFER, "https://youtu.be/" + two.publicationId(), two.publishedAt());
    }

    @Test
    void groupIsRetainedThroughTheLastPostsDeadlineAndExpiredAsAUnit() {
        Post newer = tiktok();
        Post older = new Post("TIKTOK", tiktok().publicationId(), published().minus(Duration.ofDays(6)));
        var group = request(newer, older);
        bot(CLAIM, group).andExpect(status().isOk());
        var requestId = group.get("requestId");
        Instant expiry = jdbc.queryForObject("SELECT expires_at FROM topgift_claim WHERE source='BOT' AND request_id=?",
                Timestamp.class, requestId).toInstant();
        assertThat(expiry).isAfter(newer.publishedAt().plus(Duration.ofDays(7)));
        registry.expire();
        bot(CHECK, request(older)).andExpect(status().isConflict());
        jdbc.update("UPDATE topgift_claim SET expires_at=now()-interval '1 second' WHERE source='BOT' AND request_id=?",
                requestId);
        registry.expire();
        bot(CHECK, group).andExpect(status().isOk(), jsonPath("$.status").value("AVAILABLE"));
    }

    @Test
    void simultaneousOfferAndBotSubmissionHaveExactlyOneWinner() throws Exception {
        for (int round = 0; round < 5; round++) {
            Post clip = tiktok();
            var request = request(clip);
            var results = race(() -> offerClaim(OFFER, clip), () -> bot(CLAIM, request).status());
            assertThat(results).containsExactlyInAnyOrder(200, 409);
            assertThat(bot(CLAIM, request).status()).isEqualTo(results.getLast());
            assertThat(offerClaim(SECOND_OFFER, clip)).isEqualTo(409);
        }
    }

    @Test
    void invalidDatesUnknownLinksAndExpiredPostsAreRejectedOnlyInScope() {
        Post clip = tiktok();
        Post expired = new Post("TIKTOK", clip.publicationId(), Instant.now().minus(Duration.ofDays(7)).minusSeconds(1));
        bot(CLAIM, request(expired)).andExpect(status().isUnprocessableEntity(), jsonPath("$.status").value("EXPIRED"));
        assertThat(offerClaim(OFFER, expired)).isEqualTo(400);
        assertThat(offerClaim(UUID.randomUUID(), expired)).isEqualTo(200);
        assertCheckRejected(400, OFFER, clip.url(), null);
        assertCheckRejected(400, OFFER, "https://vm.tiktok.com/short/", clip.publishedAt());

        Post future = new Post("TIKTOK", clip.publicationId(), Instant.now().plus(Duration.ofDays(1)));
        assertThat(offerClaim(OFFER, future)).isEqualTo(400);
        var tooMany = Stream.generate(TopgiftRegistryBusinessTest::tiktok).limit(10).toArray(Post[]::new);
        for (var body : List.of(request(future), request(), request(clip, clip), request(tooMany),
                request(new Post("TELEGRAM", "sent", published())),
                request(new Post("TIKTOK", "not-an-id", published())))) {
            bot(CLAIM, body).andExpect(status().isUnprocessableEntity(), jsonPath("$.status").value("INVALID"));
        }
        bot(CLAIM, request(clip)).andExpect(status().isOk(), jsonPath("$.status").value("CLAIMED"));
    }

    private void assertCheckRejected(int expectedStatus, UUID campaign, String url, Instant at) {
        assertThatThrownBy(() -> registry.check(campaign, url, at))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(expectedStatus));
    }

    private Resp bot(String endpoint, Map<String, Object> request) {
        return call(post(endpoint).header(HEADER, KEY), null, request);
    }

    private int offerClaim(UUID campaign, Post clip) {
        try {
            registry.claim(campaign, UUID.randomUUID(), clip.url(), clip.publishedAt());
            return 200;
        } catch (ResponseStatusException e) {
            return e.getStatusCode().value();
        }
    }

    private static List<Integer> race(Callable<Integer> one, Callable<Integer> two) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return one.call();
            });
            var second = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return two.call();
            });
            return List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        }
    }

    private static Map<String, Object> request(Post... posts) {
        return Map.of("requestId", UUID.randomUUID().toString(), "posts", List.of(posts));
    }

    private static Post tiktok() {
        long id = ThreadLocalRandom.current().nextLong(7_000_000_000_000_000_000L, 8_000_000_000_000_000_000L);
        return new Post("TIKTOK", Long.toString(id), published());
    }

    private static Instant published() {
        return Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
    }

    private record Post(String platform, String publicationId, Instant publishedAt) {
        String url() {
            return "https://www.tiktok.com/@author/video/" + publicationId;
        }
    }
}
