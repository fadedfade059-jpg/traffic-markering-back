package ru.trafficmarkering.service.moderation;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;

/** Даты для админа включительны. В БД используем полуинтервал по Москве. */
record DigestPeriod(LocalDate first, LocalDate last) {

    static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu")
            .withResolverStyle(ResolverStyle.STRICT);

    static DigestPeriod checked(LocalDate from, LocalDate to, LocalDate today) {
        if (from == null || to == null || from.getYear() < 1 || from.isAfter(to)
                || to.isAfter(today) || ChronoUnit.DAYS.between(from, to) >= 365) {
            throw new IllegalArgumentException("Выберите от 1 до 365 дней по Москве, не позднее сегодняшней даты.");
        }
        return new DigestPeriod(from, to);
    }

    static DigestPeriod parse(String input, LocalDate today) {
        String arg = input.strip();
        if (arg.isEmpty() || arg.equals("yesterday")) {
            return new DigestPeriod(today.minusDays(1), today.minusDays(1));
        }
        if (arg.equals("today")) {
            return new DigestPeriod(today, today);
        }
        if (arg.matches("[0-9]{1,3}")) {
            return checked(today.minusDays(Integer.parseInt(arg) - 1L), today, today);
        }
        try {
            String[] dates = arg.split("\\s+", 3);
            if (dates.length <= 2) {
                LocalDate first = LocalDate.parse(dates[0], DATE);
                LocalDate last = dates.length == 1 ? first : LocalDate.parse(dates[1], DATE);
                return checked(first, last, today);
            }
        } catch (DateTimeException ignored) {
            // Единая подсказка для даты с неверным форматом или несуществующего дня.
        }
        throw new IllegalArgumentException("Укажите дату или две даты через пробел в формате ДД.ММ.ГГГГ.");
    }

    Instant start() {
        return first.atStartOfDay(MOSCOW).toInstant();
    }

    Instant end() {
        return last.plusDays(1).atStartOfDay(MOSCOW).toInstant();
    }

    String title() {
        return first.equals(last) ? DATE.format(first) : DATE.format(first) + " – " + DATE.format(last);
    }
}
