package ru.trafficmarkering.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Начисление креатору за просмотры: views / 1000 * ставка, округление ВНИЗ до цента —
 * платформа не выплачивает больше, чем реально набрано. Результат не превышает остаток
 * бюджета объявления: закончился бюджет — начисление обрезается.
 */
public final class PayoutCalculator {

    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);

    private PayoutCalculator() {
    }

    /** Снижение модератором: от суммы после всех лимитов, с округлением выплаты вниз до целого цента. */
    public static long afterReduction(long amount, Integer percent) {
        if (percent == null) {
            return amount;
        }
        if (percent < 1 || percent > 99) {
            throw new IllegalArgumentException("Снижение должно быть от 1 до 99 процентов");
        }
        return BigDecimal.valueOf(amount)
                .multiply(BigDecimal.valueOf(100L - percent, 2))
                .setScale(0, RoundingMode.DOWN)
                .longValueExact();
    }

    public static long accrual(long views, long ratePerThousandKopecks, long budgetRemainingKopecks) {
        if (views < 0) {
            throw new IllegalArgumentException("Просмотры не могут быть отрицательными: " + views);
        }
        if (ratePerThousandKopecks < 0) {
            throw new IllegalArgumentException("Ставка не может быть отрицательной: " + ratePerThousandKopecks);
        }
        if (budgetRemainingKopecks < 0) {
            throw new IllegalArgumentException("Остаток бюджета не может быть отрицательным: " + budgetRemainingKopecks);
        }
        return BigDecimal.valueOf(views)
                .multiply(BigDecimal.valueOf(ratePerThousandKopecks))
                .divide(THOUSAND, 0, RoundingMode.DOWN)
                .min(BigDecimal.valueOf(budgetRemainingKopecks))
                .longValueExact();
    }
}
