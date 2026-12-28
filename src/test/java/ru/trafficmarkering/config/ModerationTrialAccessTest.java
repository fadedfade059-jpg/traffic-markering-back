package ru.trafficmarkering.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.trafficmarkering.model.Role;

import static org.assertj.core.api.Assertions.assertThat;

class ModerationTrialAccessTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"production", "preview", "dev", "development-copy", "Development"})
    void onlyExactDevelopmentNameGrantsAdminAccess(String environment) {
        assertThat(new ModerationTrialAccess(environment).requiredRole()).isEqualTo(Role.SUPER_ADMIN);
    }
}
