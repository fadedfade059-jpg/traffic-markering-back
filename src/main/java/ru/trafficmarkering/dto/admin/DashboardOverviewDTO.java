package ru.trafficmarkering.dto.admin;

/**
 * Все суммы в центах USD. current и previous относятся к смежным интервалам
 * [from, to) и [previousFrom, from). За всё время границ начала и сравнения нет.
 * queue и funds отражают состояние всей площадки на момент отчёта.
 */
public record DashboardOverviewDTO(
        String from, String to, String previousFrom,
        Period current, Period previous, Queue queue, Funds funds
) {
    /**
     * Статусы, просмотры и начисления роликов берутся на момент отчёта по дате подачи.
     * returningAuthors — подавшие ранее начала интервала, за всё время null.
     * earningKopecks — отдельный поток проводок EARNING по их собственной дате.
     */
    public record Period(
            long creators, long customers, long authors, Long returningAuthors,
            long submitted, long approved, long pending, long rejected,
            long views, long approvedViews, long accruedKopecks, long newCampaigns,
            long earningKopecks, long topUpsKopecks, long commissionKopecks, long partnerRewardsKopecks
    ) {}

    /**
     * Возраст ожидания в полных часах, при пустой очереди null. Как в ModerationCard,
     * ноль без синхронизации и без подачи по снимку означает отсутствие замера.
     * Разница начислено минус зачислено включает удержания и не означает просрочку.
     */
    public record Queue(
            long pending, long over24h, long over72h, Long oldestHours, long unknownViews,
            long unpaidApproved, long uncreditedKopecks
    ) {}

    /** Доступный остаток ограничен нулём отдельно для каждого активного оффера. */
    public record Funds(
            long active, long paused, long completed, long activeCustomers,
            long activeBudgetKopecks, long activeSpentKopecks, long activeRemainingKopecks,
            long lowBudget, long idle, long handedOff
    ) {}
}
