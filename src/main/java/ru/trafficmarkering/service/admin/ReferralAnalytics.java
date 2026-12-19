package ru.trafficmarkering.service.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.dto.admin.ReferralAnalyticsDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.ReferralAnalyticsRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReferralAnalytics {
    private final CurrentUserService currentUser;
    private final ReferralAnalyticsRepository repository;

    public ReferralAnalyticsDTO dashboard(Integer days) {
        boolean finance = currentUser.require(Role.ADMIN).getRole() == Role.SUPER_ADMIN;
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return repository.report(AnalyticsPeriod.start(days, now), now, finance, true);
    }

    /** Внутренний вызов планировщика. Получателя и его доступ к суммам проверяем перед отправкой. */
    public ReferralAnalyticsDTO summary(Instant from, Instant to) {
        return repository.report(from, to, true, false);
    }
}
