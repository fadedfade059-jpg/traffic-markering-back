package ru.trafficmarkering.service.admin;

import ru.trafficmarkering.dto.admin.TrafficLinkDTO;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface TrafficLinkService {

    List<TrafficLinkDTO> list(Integer days);

    TrafficLinkDTO create(String name);

    void setEnabled(String code, boolean enabled);

    boolean recordVisit(String code, UUID eventId);

    /** Повтор одного запроса браузера после перезагрузки должен получить ту же квитанцию. */
    boolean acceptBrowserVisit(String code, UUID eventId);

    /** Для ежедневной сводки. Левая граница включена, правая исключена. */
    long countVisits(Instant fromInclusive, Instant toExclusive);
}
