package ru.trafficmarkering.model.fraud;

/**
 * Репутация креатора. Новички и проверенные работают по условиям оффера.
 * Для ограниченного действует потолок, деньги доступны только после ручной
 * проверки каждого ролика, заблокированный не может откликаться и ничего не получает.
 */
public enum TrustLevel {
    NEW("Новичок"),
    TRUSTED("Проверенный"),
    RESTRICTED("Ограничен"),
    BLOCKED("Заблокирован");

    private final String description;

    TrustLevel(String description) {
        this.description = description;
    }

    public String getDescription() {
        return description;
    }

    /** Оплачиваемые просмотры одного ролика режутся потолком из настроек. */
    public boolean capsPayableViews() {
        return this == RESTRICTED;
    }

    /** Ночное зачисление ждёт статуса VERIFIED по каждому отклику. */
    public boolean requiresManualVerification() {
        return this == RESTRICTED;
    }

    public boolean blocksCredit() {
        return this == BLOCKED;
    }

    public boolean blocksApplications() {
        return this == BLOCKED;
    }
}
