package ru.trafficmarkering.model.wallet;

public enum WalletTransactionType {
    TOP_UP("Пополнение"),
    WITHDRAWAL("Вывод USDT (TRC-20)"),
    ALLOCATION("Резерв под объявление"),
    RELEASE("Возврат из объявления"),
    EARNING("Начисление за просмотры"),
    PAYOUT("Выплата USDT"),
    REFERRAL_REWARD("Партнёрское вознаграждение"),
    /** Супер-админ зачислил деньги, пришедшие напрямую мимо заявки: с номером транзакции, без комиссии */
    ADMIN_CREDIT("Начисление администратором");

    private final String description;

    WalletTransactionType(String description) {
        this.description = description;
    }

    public String getDescription() {
        return description;
    }

    public boolean isExternal() {
        return this == TOP_UP || this == WITHDRAWAL || this == PAYOUT;
    }

    /** У операции есть перевод вне платформы (Transfer): внешние операции и ручное зачисление */
    public boolean hasTransfer() {
        return isExternal() || this == ADMIN_CREDIT;
    }

    public boolean settlesOnConfirm() {
        return this == TOP_UP;
    }

    public boolean chargesCommissionOnTop() {
        return this == TOP_UP;
    }
}
