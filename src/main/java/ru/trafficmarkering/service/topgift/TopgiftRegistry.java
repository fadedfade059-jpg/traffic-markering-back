package ru.trafficmarkering.service.topgift;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.application.Platform;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class TopgiftRegistry {

    static final Duration WINDOW = Duration.ofDays(7);
    private final TopgiftSettings settings;
    private final JdbcTemplate jdbc;

    @Transactional(readOnly = true)
    public void check(UUID campaignId, String url, Instant publishedAt) {
        if (!settings.campaigns().contains(campaignId)) return;
        requireRecent(publishedAt);
        checkLink(campaignId, url);
    }

    /** Пробная модерация может проверить ссылку без токена площадки. Брони и денег не создаёт. */
    @Transactional(readOnly = true)
    public void checkLink(UUID campaignId, String url) {
        if (campaignId == null || !settings.campaigns().contains(campaignId)) return;
        if (taken(websiteKey(url))) throw alreadySubmitted();
    }

    /** Входит в ту же транзакцию, что и переход к модерации. Ошибка откатывает обе операции. */
    @Transactional
    public void claim(UUID campaignId, UUID applicationId, String url, Instant publishedAt) {
        if (!settings.campaigns().contains(campaignId)) return;
        requireRecent(publishedAt);
        PublicationKey key = websiteKey(url);
        try {
            reserve("OFFER", applicationId.toString(), Map.of(key, publishedAt));
        } catch (Conflict conflict) {
            throw alreadySubmitted();
        }
    }

    static boolean eligible(Instant publishedAt, Instant now) {
        return publishedAt != null && !publishedAt.isAfter(now) && !publishedAt.isBefore(now.minus(WINDOW));
    }

    private void requireRecent(Instant publishedAt) {
        if (!eligible(publishedAt, Instant.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Для TopGift нужна подтверждённая дата публикации в пределах последних 7 суток. Проверьте ссылку и повторите расчёт.");
        }
    }

    private PublicationKey websiteKey(String url) {
        return PublicationKey.fromUrl(url).orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Не удалось определить публикацию. Вставьте полную ссылку на ролик TopGift."));
    }

    private ResponseStatusException alreadySubmitted() {
        return new ResponseStatusException(HttpStatus.CONFLICT,
                "Этот ролик уже подан в TopGift через бота или Offer. Выберите другой ролик.");
    }

    public record Post(Platform platform, String publicationId, Instant publishedAt) {}
    public record Request(String requestId, List<Post> posts) {}

    enum Result { AVAILABLE, CLAIMED, DUPLICATE, REQUEST_MISMATCH, INVALID, EXPIRED }

    /** Исключение выходит за границу транзакции: конфликт даже последней ссылки отменяет всю группу. */
    static final class Conflict extends RuntimeException {
        final Result result;

        Conflict(Result result) {
            super(result.name());
            this.result = result;
        }
    }

    @Transactional
    public Result fromBot(Request request, boolean submit) {
        if (request.requestId() == null || !request.requestId().matches("[A-Za-z0-9_-]{8,80}")
                || request.posts() == null || request.posts().isEmpty() || request.posts().size() > 9) {
            return Result.INVALID;
        }
        Instant now = Instant.now();
        SortedMap<PublicationKey, Instant> posts = new TreeMap<>();
        for (Post post : request.posts()) {
            if (post == null || !PublicationKey.valid(post.platform(), post.publicationId())
                    || post.publishedAt() == null || post.publishedAt().isAfter(now)
                    || posts.put(new PublicationKey(post.platform(), post.publicationId()), post.publishedAt()) != null) {
                return Result.INVALID;
            }
        }
        // После обрыва связи бот должен узнать результат даже на границе седьмых суток.
        if (submit && replay("BOT", request.requestId(), payload(posts))) return Result.CLAIMED;
        if (posts.values().stream().anyMatch(date -> !eligible(date, now))) return Result.EXPIRED;
        if (!submit) return posts.keySet().stream().anyMatch(this::taken) ? Result.DUPLICATE : Result.AVAILABLE;
        reserve("BOT", request.requestId(), posts);
        return Result.CLAIMED;
    }

    private boolean taken(PublicationKey key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM topgift_publication WHERE platform = ? AND publication_id = ?)
                """, Boolean.class, key.platform().name(), key.publicationId()));
    }

    private static String payload(Map<PublicationKey, Instant> posts) {
        return posts.entrySet().stream().map(e -> e.getKey().platform() + ":" + e.getKey().publicationId()
                + ":" + e.getValue()).collect(Collectors.joining(","));
    }

    private boolean replay(String source, String requestId, String payload) {
        List<String> previous = jdbc.queryForList("""
                SELECT payload FROM topgift_claim WHERE source = ? AND request_id = ? FOR SHARE
                """, String.class, source, requestId);
        if (previous.isEmpty()) return false;
        if (!previous.getFirst().equals(payload)) throw new Conflict(Result.REQUEST_MISMATCH);
        return true;
    }

    private void reserve(String source, String requestId, Map<PublicationKey, Instant> posts) {
        String payload = payload(posts);
        // Держим группу до конца окна самого нового поста и ещё сутки для повторов после сетевых ошибок.
        Instant expiry = posts.values().stream().max(Instant::compareTo).orElseThrow().plus(WINDOW).plus(Duration.ofDays(1));
        int created = jdbc.update("""
                INSERT INTO topgift_claim (source, request_id, payload, expires_at) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, source, requestId, payload, Timestamp.from(expiry));
        if (created == 0) {
            if (replay(source, requestId, payload)) return;
            throw new Conflict(Result.REQUEST_MISMATCH);
        }
        // Порядок един для всех групп, иначе две одновременные заявки A,B и B,A могут заблокировать друг друга.
        for (PublicationKey key : posts.keySet()) {
            int inserted = jdbc.update("""
                    INSERT INTO topgift_publication (platform, publication_id, source, request_id)
                    VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, key.platform().name(), key.publicationId(), source, requestId);
            if (inserted == 0) throw new Conflict(Result.DUPLICATE);
        }
    }

    @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.HOURS)
    public void expire() {
        jdbc.update("DELETE FROM topgift_claim WHERE expires_at < now()");
    }
}
