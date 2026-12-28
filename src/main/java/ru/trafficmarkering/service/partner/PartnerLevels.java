package ru.trafficmarkering.service.partner;

import ru.trafficmarkering.model.Role;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

public final class PartnerLevels {
    public record Level(int threshold, int rateBps) {}

    private static final List<Level> CREATORS = List.of(
            new Level(0, 500), new Level(10, 750), new Level(30, 1000), new Level(100, 1500));
    private static final List<Level> CUSTOMERS = List.of(
            new Level(0, 500), new Level(3, 750), new Level(10, 1000));

    private PartnerLevels() {}

    public static List<Level> levels(Role role) {
        return switch (role) {
            case CREATOR -> CREATORS;
            case CUSTOMER -> CUSTOMERS;
            default -> throw new IllegalArgumentException("Invalid referral role");
        };
    }

    public static int rate(Role role, int active, boolean legacy) {
        if (role == Role.CUSTOMER && legacy) return 1000;
        int rate = 0;
        for (Level step : levels(role)) {
            if (active < step.threshold()) break;
            rate = step.rateBps();
        }
        return rate;
    }

    public static long reward(long cents, int rateBps) {
        if (cents <= 0) return 0;
        return BigDecimal.valueOf(cents).multiply(BigDecimal.valueOf(rateBps, 4))
                .setScale(0, RoundingMode.DOWN).longValueExact();
    }
}
