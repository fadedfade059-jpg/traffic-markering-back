package ru.trafficmarkering.repository;

import ru.trafficmarkering.dto.admin.TrafficLinkDTO;

import java.time.Instant;
import java.util.List;

public interface GetterTrafficLinks {

    List<TrafficLinkDTO> list(Instant since);

    long countVisits(Instant fromInclusive, Instant toExclusive);
}
