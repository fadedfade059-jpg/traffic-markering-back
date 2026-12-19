package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DigestPeriodTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 19);

    @Test
    void includesBothDatesInMoscowAndSupportsShortcuts() {
        var period = DigestPeriod.parse("01.12.2026 15.12.2026", TODAY);
        assertThat(period.start()).isEqualTo(Instant.parse("2026-11-30T21:00:00Z"));
        assertThat(period.end()).isEqualTo(Instant.parse("2026-12-15T21:00:00Z"));
        assertThat(period.title()).isEqualTo("01.12.2026 – 15.12.2026");
        assertThat(DigestPeriod.parse("", TODAY)).isEqualTo(DigestPeriod.parse("18.12.2026", TODAY));
        assertThat(DigestPeriod.parse("today", TODAY)).isEqualTo(DigestPeriod.parse("1", TODAY));
        assertThat(DigestPeriod.parse("7", TODAY).title()).isEqualTo("13.12.2026 – 19.12.2026");
        assertThat(DigestPeriod.parse("365", TODAY).first()).isEqualTo(TODAY.minusDays(364));
    }

    @Test
    void rejectsFutureDatesInvalidDaysAndOverlongRanges() {
        for (String invalid : List.of("0", "366", "29.02.2026", "20.12.2026", "15.12.2026 01.12.2026",
                "01.01.2025 01.01.2026", "01.12.2026 18.12.2026 19.12.2026")) {
            assertThatThrownBy(() -> DigestPeriod.parse(invalid, TODAY)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
