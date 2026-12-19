package ru.trafficmarkering.service.partner;

import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import static org.assertj.core.api.Assertions.assertThat;

class PartnerLevelsTest {
    @Test
    void thresholdsAndLegacyRatesAreIsolatedByRole() {
        for (int n = 0; n <= 110; n++) {
            int creators = n < 10 ? 500 : n < 30 ? 750 : n < 100 ? 1000 : 1500;
            int customers = n < 3 ? 500 : n < 10 ? 750 : 1000;
            assertThat(PartnerLevels.rate(Role.CREATOR, n, false)).isEqualTo(creators);
            assertThat(PartnerLevels.rate(Role.CREATOR, n, true)).isEqualTo(creators);
            assertThat(PartnerLevels.rate(Role.CUSTOMER, n, false)).isEqualTo(customers);
            assertThat(PartnerLevels.rate(Role.CUSTOMER, n, true)).isEqualTo(1000);
        }
    }

    @Test
    void centsAreRoundedDownOncePerChargeWithoutOverflow() {
        assertThat(PartnerLevels.reward(19, 500)).isZero();
        assertThat(PartnerLevels.reward(20, 500)).isEqualTo(1);
        assertThat(PartnerLevels.reward(999, 750)).isEqualTo(74);
        assertThat(PartnerLevels.reward(1000, 750)).isEqualTo(75);
        assertThat(PartnerLevels.reward(Long.MAX_VALUE, 1000)).isEqualTo(Long.MAX_VALUE / 10);
    }
}
