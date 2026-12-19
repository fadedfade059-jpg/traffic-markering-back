package ru.trafficmarkering.service.auth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.trafficmarkering.repository.TrafficRegistrationStore;

import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class SourceAnalytics {

    private final TrafficRegistrationStore registrations;
    private final CurrentUserService currentUser;

    public boolean enabled() {
        return registrations.attributed(currentUser.require().getId());
    }

    public void revoke() {
        registrations.revoke(currentUser.require().getId());
    }

    // Запрос профиля с валидной сессией в том числе после повторного открытия сайта и мини-приложения.
    public void onSessionLoaded(long userId) {
        try {
            registrations.noteReturn(userId);
        } catch (DataAccessException e) {
            log.warn("Не удалось обновить статистику возвратов", e);
        }
    }

    @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.HOURS)
    public void expire() {
        registrations.expire();
    }
}
