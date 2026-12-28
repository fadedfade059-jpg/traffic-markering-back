package ru.trafficmarkering.service.topgift;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;

/** Подключаются только явно указанные офферы. Ключ бота не даёт прав на прочие API. */
@Component
final class TopgiftSettings {
    private final Set<UUID> campaigns;
    private final byte[] key;

    TopgiftSettings(@Value("${TOPGIFT_CAMPAIGN_IDS:}") Set<UUID> campaigns,
                    @Value("${TOPGIFT_BRIDGE_KEY:}") String key) {
        this.campaigns = Set.copyOf(campaigns);
        if (!campaigns.isEmpty() && !key.matches("[a-f0-9]{64}")) {
            throw new IllegalStateException("Для подключения TopGift нужен отдельный ключ интеграции");
        }
        this.key = key.getBytes(StandardCharsets.UTF_8);
    }

    Set<UUID> campaigns() {
        return campaigns;
    }

    boolean authorized(String presented) {
        return !campaigns.isEmpty() && presented != null && presented.length() == 64
                && MessageDigest.isEqual(key, presented.getBytes(StandardCharsets.UTF_8));
    }
}
