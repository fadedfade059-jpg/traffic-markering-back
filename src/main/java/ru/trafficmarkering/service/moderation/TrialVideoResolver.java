package ru.trafficmarkering.service.moderation;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsException;
import ru.trafficmarkering.util.VideoUrls;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** У теста нет аккаунта автора и оплачиваемого отклика. Проверяем адрес до передачи загрузчику бота. */
@Slf4j
@Component
@RequiredArgsConstructor
public class TrialVideoResolver {

    private static final Pattern WATCH_ID = Pattern.compile("(?:^|&)v=([A-Za-z0-9_-]{6,64})(?:&|$)");
    private final ScrapeCreatorsApi scrape;

    public record Video(Platform platform, String url, Long views) {
    }

    public Video resolve(String raw, Long views) {
        String url = videoUrl(raw);
        Platform platform = VideoUrls.detectPlatform(url);
        if (views == null && scrape.isConfigured()) {
            try {
                views = scrape.video(platform, url).views();
            } catch (ScrapeCreatorsException e) {
                log.info("Тестовая заявка: нет замера {} (код {})", platform, e.status());
            }
        }
        return new Video(platform, url, views);
    }

    /**
     * Разрешаем только адреса роликов. Убираем параметры пересылки и перехода на другие страницы.
     * Короткие ссылки TikTok отдаём загрузчику напрямую: для теста не нужен поиск дублей через
     * ShortLinkResolver, который следует за произвольными заголовками Location.
     */
    private static String videoUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid();
        }
        String value = raw.strip();
        URI uri;
        try {
            uri = URI.create(value.matches("(?i)^https?://.*") ? value : "https://" + value);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        // Равенство authority и host исключает учётные данные и нестандартные порты.
        if (uri.getHost() == null || !uri.getHost().equalsIgnoreCase(uri.getRawAuthority())) {
            throw invalid();
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
        boolean valid = switch (host) {
            case "tiktok.com", "www.tiktok.com", "m.tiktok.com" ->
                    path.matches("/(?:@[A-Za-z0-9_.]+/|share/)?video/[0-9]{6,32}/?")
                            || path.matches("/v/[0-9]{6,32}\\.html")
                            || path.matches("/t/[A-Za-z0-9_-]{5,64}/?");
            case "vm.tiktok.com", "vt.tiktok.com" -> path.matches("/[A-Za-z0-9_-]{5,64}/?");
            case "instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am" ->
                    path.matches("/(?:[A-Za-z0-9_][A-Za-z0-9_.]*/)?reels?/[A-Za-z0-9_-]{5,64}/?");
            case "youtu.be", "www.youtu.be" -> path.matches("/[A-Za-z0-9_-]{6,64}/?");
            case "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" -> {
                if (path.equals("/watch") && uri.getRawQuery() != null) {
                    Matcher id = WATCH_ID.matcher(uri.getRawQuery());
                    if (!id.find()) {
                        throw invalid();
                    }
                    path = "/watch?v=" + id.group(1);
                    yield true;
                }
                yield path.matches("/(?:shorts|embed|live|v)/[A-Za-z0-9_-]{6,64}/?");
            }
            default -> false;
        };
        if (!valid) {
            throw invalid();
        }
        return "https://" + host + path;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Вставьте ссылку на ролик TikTok, Instagram Reels или YouTube");
    }
}
