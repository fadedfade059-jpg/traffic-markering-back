package ru.trafficmarkering.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.Role;

/** Единственное исключение для ADMIN — тестовые заявки в окружении development на Railway. */
@Component
public final class ModerationTrialAccess {

    public static final String PATH = "/api/superadmin/moderation/tests";

    private final Role requiredRole;

    public ModerationTrialAccess(@Value("${RAILWAY_ENVIRONMENT_NAME:}") String environmentName) {
        this.requiredRole = "development".equals(environmentName) ? Role.ADMIN : Role.SUPER_ADMIN;
    }

    public Role requiredRole() {
        return requiredRole;
    }
}
