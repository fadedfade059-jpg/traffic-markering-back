package ru.trafficmarkering.service.topgift;

import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.util.VideoUrls;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Общий ключ сайта и бота. В Instagram используем shortcode, в TikTok сохраняем все цифры ID. */
record PublicationKey(Platform platform, String publicationId) implements Comparable<PublicationKey> {

    private static final Pattern TIKTOK = Pattern.compile("/(?:@[A-Za-z0-9_.]+/|share/)?video/([0-9]+)/?");
    private static final Pattern TIKTOK_MOBILE = Pattern.compile("/v/([0-9]+)\\.html");
    // У /share/reel/... последняя часть — токен пересылки. Его нельзя считать shortcode.
    private static final Pattern INSTAGRAM = Pattern.compile(
            "/(?:(?!(?:share|reels?|p)/)[A-Za-z0-9_][A-Za-z0-9_.]*/)?(?:reels?|p)/([A-Za-z0-9_-]+)/?");
    private static final Pattern YOUTUBE = Pattern.compile("/(?:shorts|embed|live|v)/([A-Za-z0-9_-]+)/?");
    private static final Pattern YOUTU_BE = Pattern.compile("/([A-Za-z0-9_-]+)/?");

    static boolean valid(Platform platform, String publicationId) {
        if (platform == null || publicationId == null) {
            return false;
        }
        return switch (platform) {
            case TIKTOK -> publicationId.matches("[1-9][0-9]{5,31}");
            case INSTAGRAM -> publicationId.matches("[A-Za-z0-9_-]{1,64}");
            case YOUTUBE_SHORTS -> publicationId.matches("[A-Za-z0-9_-]{11}");
            case TELEGRAM -> false;
        };
    }

    /** Получаем уже развёрнутую ссылку из SubmittedVideo. Неразрешённая короткая ссылка не даёт ключа. */
    static Optional<PublicationKey> fromUrl(String url) {
        if (url == null || url.isBlank()) {
            return Optional.empty();
        }
        String value = url.strip();
        URI uri;
        try {
            uri = URI.create(value.contains("://") ? value : "https://" + value);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || !uri.getHost().equalsIgnoreCase(uri.getRawAuthority())) {
            return Optional.empty();
        }
        String path = uri.getRawPath();
        return switch (uri.getHost().toLowerCase(Locale.ROOT)) {
            case "tiktok.com", "www.tiktok.com", "m.tiktok.com" -> {
                String id = extract(path.startsWith("/v/") ? TIKTOK_MOBILE : TIKTOK, path);
                String providerId = VideoUrls.tiktokVideoId(value);
                yield providerId != null && !providerId.equals(id) ? Optional.empty() : key(Platform.TIKTOK, id);
            }
            case "instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am" ->
                    key(Platform.INSTAGRAM, extract(INSTAGRAM, path));
            case "youtu.be", "www.youtu.be" -> youtube(uri, YOUTU_BE);
            case "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" -> youtube(uri, YOUTUBE);
            default -> Optional.empty();
        };
    }

    private static Optional<PublicationKey> youtube(URI uri, Pattern pathPattern) {
        String path = uri.getRawPath();
        boolean watch = pathPattern == YOUTUBE && path.equals("/watch");
        String id = watch ? null : extract(pathPattern, path);
        if (uri.getRawQuery() != null) {
            for (String field : uri.getRawQuery().split("&")) {
                String[] pair = field.split("=", 2);
                // Запрещаем второй v, в том числе замаскированный через %76.
                if (pair[0].contains("%")) {
                    return Optional.empty();
                }
                if (pair[0].equals("v")) {
                    if (!watch || id != null || pair.length != 2) {
                        return Optional.empty();
                    }
                    id = pair[1];
                }
            }
        }
        // Счётчик просмотров не должен найти другой ID, например во вложенной ссылке.
        return id != null && id.equals(VideoUrls.youtubeVideoId(uri.toString()))
                ? key(Platform.YOUTUBE_SHORTS, id) : Optional.empty();
    }

    private static String extract(Pattern pattern, String path) {
        Matcher match = pattern.matcher(path);
        return match.matches() ? match.group(1) : null;
    }

    private static Optional<PublicationKey> key(Platform platform, String id) {
        return valid(platform, id) ? Optional.of(new PublicationKey(platform, id)) : Optional.empty();
    }

    @Override
    public int compareTo(PublicationKey other) {
        int byPlatform = platform.name().compareTo(other.platform.name());
        return byPlatform == 0 ? publicationId.compareTo(other.publicationId) : byPlatform;
    }
}
