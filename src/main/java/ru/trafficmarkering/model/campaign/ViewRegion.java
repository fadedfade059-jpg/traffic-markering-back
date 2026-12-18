package ru.trafficmarkering.model.campaign;

/**
 * На какую аудиторию рассчитан оффер. Ориентир для креаторов: географию просмотров при подаче
 * и в расчёте не проверяем — автоматически её не получить, оплачиваются все просмотры.
 */
public enum ViewRegion {
    CIS("СНГ"),
    WORLD("Весь мир");

    private final String description;

    ViewRegion(String description) {
        this.description = description;
    }

    public String getDescription() {
        return description;
    }
}
