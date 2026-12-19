package ru.trafficmarkering.repository;

import ru.trafficmarkering.dto.admin.TrafficLinkDTO;
import ru.trafficmarkering.model.social.SocialLinkMethod;

import java.time.Instant;
import java.util.List;

public interface GetterTrafficLinks {

    List<TrafficLinkDTO> list(Instant since, SocialLinkMethod method);

    long countVisits(Instant fromInclusive, Instant toExclusive);
}
