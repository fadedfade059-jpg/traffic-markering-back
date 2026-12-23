package ru.trafficmarkering.dto.admin;

import java.util.List;

/** Денежные значения в центах. Даты в UTC, границы корзин сроков по Москве. */
public record PayoutDashboardDTO(
        String from, String asOf, int holdDays, long minimumKopecks, String nextCreditAt,
        int linkedChats, boolean chatLinked,
        long walletKopecks, long eligibleWallets, long eligibleKopecks, long blockedWalletKopecks,
        long uncreditedKopecks, long frozenKopecks, long unscheduledKopecks,
        List<Forecast> forecast,
        Totals pending, Totals overdue, Totals dueWithinDay, Totals sent,
        Totals submitted, Totals submittedPending, Totals submittedSent, Totals submittedConfirmed,
        Totals submittedCancelled, Totals submittedRejected, Totals submittedOther,
        List<Day> deadlines, List<Request> urgent) {

    public record Forecast(String creditAt, long creditKopecks, long newlyEligible, long newBalanceKopecks) {}
    public record Totals(long count, long grossKopecks, long netKopecks) {}
    public record Day(String date, Totals pending) {}
    public record Request(String publicId, String createdAt, String approvedAt, String dueAt,
                          long grossKopecks, long netKopecks, boolean overdue, boolean claimed) {}
}
