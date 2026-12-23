package ru.trafficmarkering.repository;

import ru.trafficmarkering.model.profile.CreatorProfile;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface GetterCreatorProfile {

    /** Профиль креатора по id учётной записи: связь один-к-одному, поэтому не список. */
    Optional<CreatorProfile> getByUserId(Long userId);

    /** Актуальные поля профиля под блокировкой до завершения транзакции. */
    Optional<CreatorProfile> getByUserIdForUpdate(Long userId);

    /**
     * Профили сразу для пачки креаторов — чтобы список откликов не превращался
     * в N+1 запросов ради одного телеграма на карточку.
     */
    List<CreatorProfile> getAllByUserIds(Collection<Long> userIds);
}
