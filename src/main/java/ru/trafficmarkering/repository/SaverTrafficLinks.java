package ru.trafficmarkering.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface SaverTrafficLinks {

    /** Возвращает дату создания, при конфликте уникальности — пустое значение. */
    Optional<Instant> create(String code, String name, String nameKey);

    boolean setEnabled(String code, boolean enabled);

    boolean recordVisit(String code, UUID eventId);
}
