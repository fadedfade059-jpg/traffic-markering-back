package ru.trafficmarkering.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RoleTest {

    @Test
    void superAdminImpliesEveryHumanRole() {
        assertThat(Role.SUPER_ADMIN.implies(Role.ADMIN)).isTrue();
        assertThat(Role.SUPER_ADMIN.implies(Role.FINANCE_MANAGER)).isTrue();
        assertThat(Role.SUPER_ADMIN.implies(Role.CUSTOMER)).isTrue();
        assertThat(Role.SUPER_ADMIN.implies(Role.CREATOR)).isTrue();
        assertThat(Role.SUPER_ADMIN.implies(Role.SERVICE)).isFalse();
    }

    @Test
    void adminImpliesCustomerAndCreatorButNotFinance() {
        assertThat(Role.ADMIN.implies(Role.CUSTOMER)).isTrue();
        assertThat(Role.ADMIN.implies(Role.CREATOR)).isTrue();
        assertThat(Role.ADMIN.implies(Role.FINANCE_MANAGER)).isFalse();
        assertThat(Role.ADMIN.implies(Role.SUPER_ADMIN)).isFalse();
    }

    @Test
    void adminGetsPayoutsWithoutOtherFinanceSections() {
        for (Role role : Role.values()) {
            boolean allowed = role == Role.SUPER_ADMIN || role == Role.ADMIN || role == Role.FINANCE_MANAGER;
            assertThat(role.canManagePayouts()).isEqualTo(allowed);
            assertThat(role.tabs().contains(CabinetTab.PAYOUTS)).isEqualTo(allowed);
        }
        assertThat(Role.ADMIN.tabs()).doesNotContain(CabinetTab.CUSTOMER_WALLETS, CabinetTab.TOP_UPS, CabinetTab.OPERATIONS);
    }

    @Test
    void plainRolesImplyOnlyThemselves() {
        assertThat(Role.FINANCE_MANAGER.implied()).containsExactly(Role.FINANCE_MANAGER);
        assertThat(Role.CUSTOMER.implies(Role.CREATOR)).isFalse();
        assertThat(Role.CUSTOMER.isAdmin()).isFalse();
        assertThat(Role.SUPER_ADMIN.isAdmin()).isTrue();
    }

    @Test
    void superAdminTabsArePlatformManagementAndCampaignsToHandOver() {
        assertThat(Role.SUPER_ADMIN.tabs()).containsExactly(
                CabinetTab.OVERVIEW,
                CabinetTab.DASHBOARD,
                CabinetTab.CAMPAIGNS,
                CabinetTab.CUSTOMER_WALLETS,
                CabinetTab.REFERRAL,
                CabinetTab.TOP_UPS,
                CabinetTab.PAYOUTS,
                CabinetTab.OPERATIONS,
                CabinetTab.ADMIN_OFFERS,
                CabinetTab.MODERATION,
                CabinetTab.FRAUD,
                CabinetTab.CREATOR_TRUST,
                CabinetTab.USERS,
                CabinetTab.BROADCASTS,
                CabinetTab.STUDIO,
                CabinetTab.RATING);
    }

    @Test
    void usersAndAllOffersTabsBelongOnlyToSuperAdmin() {
        for (Role role : Role.values()) {
            assertThat(role.tabs().contains(CabinetTab.USERS)).isEqualTo(role == Role.SUPER_ADMIN);
            assertThat(role.tabs().contains(CabinetTab.ADMIN_OFFERS)).isEqualTo(role == Role.SUPER_ADMIN);
        }
    }

    @Test
    void dashboardTabBelongsToAdministrators() {
        for (Role role : Role.values()) {
            assertThat(role.tabs().contains(CabinetTab.DASHBOARD)).isEqualTo(role.isAdmin());
        }
    }

    @Test
    void everyHumanRoleStartsWithOverview() {
        for (Role role : Role.values()) {
            if (role == Role.SERVICE) {
                assertThat(role.tabs()).isEmpty();
            } else {
                assertThat(role.tabs()).first().isEqualTo(CabinetTab.OVERVIEW);
            }
        }
    }

    @Test
    void customerAndCreatorSeeOnlyTheirOwnCabinet() {
        assertThat(Role.CUSTOMER.tabs()).containsExactly(
                CabinetTab.OVERVIEW, CabinetTab.CAMPAIGNS, CabinetTab.WALLET, CabinetTab.REFERRAL,
                CabinetTab.RATING, CabinetTab.PROFILE);
        assertThat(Role.CREATOR.tabs()).containsExactly(
                CabinetTab.OVERVIEW, CabinetTab.BOARD, CabinetTab.APPLICATIONS, CabinetTab.EARNINGS,
                CabinetTab.REFERRAL, CabinetTab.STUDIO, CabinetTab.RATING, CabinetTab.PROFILE);
    }

    @Test
    void partnerTabIsAvailableBeforeJoiningOnlyForEligibleRoles() {
        for (Role role : Role.values()) {
            boolean eligible = role == Role.CREATOR || role == Role.CUSTOMER || role.isAdmin();
            assertThat(role.tabs().contains(CabinetTab.REFERRAL)).isEqualTo(eligible);
        }
    }

    @Test
    void ratingTabIsForEveryHuman() {
        for (Role role : Role.values()) {
            assertThat(role.tabs().contains(CabinetTab.RATING)).isEqualTo(role != Role.SERVICE);
        }
    }

    @Test
    void superAdminAndServiceAreNeverAssignable() {
        assertThat(Role.assignable()).doesNotContain(Role.SUPER_ADMIN, Role.SERVICE);
        assertThat(Role.selfRegistrable()).containsExactlyInAnyOrder(Role.CUSTOMER, Role.CREATOR);
    }
}
