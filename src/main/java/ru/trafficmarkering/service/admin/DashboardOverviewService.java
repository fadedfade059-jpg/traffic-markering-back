package ru.trafficmarkering.service.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.dto.admin.DashboardOverviewDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.DashboardOverviewRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class DashboardOverviewService {

    private final CurrentUserService currentUser;
    private final DashboardOverviewRepository repository;

    public DashboardOverviewDTO dashboard(Integer days) {
        currentUser.require(Role.SUPER_ADMIN);
        Instant to = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant from = AnalyticsPeriod.start(days, to);
        Instant previousFrom = from == null ? null : AnalyticsPeriod.start(days, from);
        return new DashboardOverviewDTO(
                from == null ? null : from.toString(), to.toString(),
                previousFrom == null ? null : previousFrom.toString(),
                repository.period(from, to), previousFrom == null ? null : repository.period(previousFrom, from),
                repository.queue(to), repository.funds(to));
    }
}
