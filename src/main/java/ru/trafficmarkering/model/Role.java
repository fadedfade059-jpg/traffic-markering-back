package ru.trafficmarkering.model;

import java.util.EnumSet;
import java.util.Set;

import static ru.trafficmarkering.model.CabinetTab.ADMIN_OFFERS;
import static ru.trafficmarkering.model.CabinetTab.APPLICATIONS;
import static ru.trafficmarkering.model.CabinetTab.BOARD;
import static ru.trafficmarkering.model.CabinetTab.BROADCASTS;
import static ru.trafficmarkering.model.CabinetTab.CAMPAIGNS;
import static ru.trafficmarkering.model.CabinetTab.CREATOR_TRUST;
import static ru.trafficmarkering.model.CabinetTab.CUSTOMER_WALLETS;
import static ru.trafficmarkering.model.CabinetTab.DASHBOARD;
import static ru.trafficmarkering.model.CabinetTab.EARNINGS;
import static ru.trafficmarkering.model.CabinetTab.FRAUD;
import static ru.trafficmarkering.model.CabinetTab.MODERATION;
import static ru.trafficmarkering.model.CabinetTab.OPERATIONS;
import static ru.trafficmarkering.model.CabinetTab.OVERVIEW;
import static ru.trafficmarkering.model.CabinetTab.PAYOUTS;
import static ru.trafficmarkering.model.CabinetTab.PROFILE;
import static ru.trafficmarkering.model.CabinetTab.RATING;
import static ru.trafficmarkering.model.CabinetTab.REFERRAL;
import static ru.trafficmarkering.model.CabinetTab.STUDIO;
import static ru.trafficmarkering.model.CabinetTab.TOP_UPS;
import static ru.trafficmarkering.model.CabinetTab.USERS;
import static ru.trafficmarkering.model.CabinetTab.WALLET;

public enum Role {
    CUSTOMER("Заказчик"),
    CREATOR("Креатор"),
    FINANCE_MANAGER("Менеджер финансов"),
    ADMIN("Администратор"),
    SUPER_ADMIN("Супер-админ"),
    /** Не человек, а внешний сервис-анализатор просмотров; в БД не хранится — только в JWT */
    SERVICE("Сервис");

    private final String description;

    Role(String description) {
        this.description = description;
    }

    public String getDescription() {
        return description;
    }

    public Set<Role> implied() {
        return switch (this) {
            case SUPER_ADMIN -> EnumSet.of(SUPER_ADMIN, ADMIN, FINANCE_MANAGER, CUSTOMER, CREATOR);
            case ADMIN -> EnumSet.of(ADMIN, CUSTOMER, CREATOR);
            default -> EnumSet.of(this);
        };
    }

    public boolean implies(Role role) {
        return implied().contains(role);
    }

    public Set<CabinetTab> tabs() {
        return switch (this) {
            case CUSTOMER -> EnumSet.of(OVERVIEW, CAMPAIGNS, WALLET, REFERRAL, RATING, PROFILE);
            case CREATOR -> EnumSet.of(OVERVIEW, BOARD, APPLICATIONS, EARNINGS, REFERRAL, STUDIO, RATING, PROFILE);
            case FINANCE_MANAGER -> EnumSet.of(OVERVIEW, RATING, CUSTOMER_WALLETS, TOP_UPS, PAYOUTS, OPERATIONS);
            case ADMIN -> EnumSet.of(OVERVIEW, DASHBOARD, BOARD, RATING, CAMPAIGNS, APPLICATIONS, WALLET, EARNINGS, REFERRAL,
                    PAYOUTS, MODERATION, FRAUD, CREATOR_TRUST, STUDIO, PROFILE);
            case SUPER_ADMIN -> EnumSet.of(OVERVIEW, DASHBOARD, RATING, CAMPAIGNS, CUSTOMER_WALLETS, REFERRAL, TOP_UPS, PAYOUTS,
                    OPERATIONS, ADMIN_OFFERS, MODERATION, FRAUD, CREATOR_TRUST, USERS, BROADCASTS, STUDIO);
            case SERVICE -> EnumSet.noneOf(CabinetTab.class);
        };
    }

    /** Управление выплатами креаторов не даёт прав на прочие финансовые операции. */
    public boolean canManagePayouts() {
        return isAdmin() || this == FINANCE_MANAGER;
    }

    public boolean isAdmin() {
        return this == ADMIN || this == SUPER_ADMIN;
    }

    public static Set<Role> selfRegistrable() {
        return EnumSet.of(CUSTOMER, CREATOR);
    }

    public static Set<Role> assignable() {
        return EnumSet.of(CUSTOMER, CREATOR, FINANCE_MANAGER, ADMIN);
    }
}
