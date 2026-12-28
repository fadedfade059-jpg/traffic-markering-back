package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Партнёрская программа: рекламодатель приглашает других и получает долю комиссии платформы с их пополнений и выводов */
class PartnerBusinessTest extends CustomerMoneySupport {

    @Test
    void partnerEarnsShareOfCommissionFromInvitedCustomer() {
        String partner = customer();
        String finance = staff(Role.FINANCE_MANAGER);

        getAs(partner, "/api/partner")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.commissionPercent").value(10))
                .andExpect(jsonPath("$.partnerSharePercent").value(5));

        JsonNode activated = postAs(partner, null, "/api/partner").andExpect(status().isOk()).json();
        String code = activated.get("code").asText();
        assertThat(activated.get("active").asBoolean()).isTrue();
        assertThat(activated.get("joinedAt").asText()).isNotBlank();
        // Повторное подключение ничего не меняет
        postAs(partner, null, "/api/partner").andExpect(status().isOk()).andExpect(jsonPath("$.code").value(code));

        // Гость по ссылке видит, кто его пригласил
        putAs(partner, Map.of("company", "  ООО Партнёр  "), "/api/profile/customer").andExpect(status().isOk());
        getAs(null, "/api/public/partners/{code}", code.toLowerCase())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.name").value("Заказчик"))
                .andExpect(jsonPath("$.company").value("ООО Партнёр"));

        // Приглашённый заказчик регистрируется по коду; креатор по той же ссылке учитывается отдельно
        String invited = register(uniqueEmail("invited"), "Приглашённый", Role.CUSTOMER, code);
        register(uniqueEmail("invited-creator"), "Креатор по ссылке", Role.CREATOR, code);
        getAs(partner, "/api/partner")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invitedCount").value(2))
                .andExpect(jsonPath("$.activeCount").value(0))
                .andExpect(jsonPath("$.groups[0].invitedCount").value(1))
                .andExpect(jsonPath("$.groups[1].invitedCount").value(1));

        // Пополнение на 1000 $: комиссия 100 $, партнёру — 5 $
        String topUp = postAs(invited, Map.of("amountKopecks", 100_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", topUp).andExpect(status().isOk());
        assertThat(balance(partner)).isEqualTo(500L);

        // Отклонённое пополнение вознаграждения не приносит
        String rejected = postAs(invited, Map.of("amountKopecks", 500_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        postAs(finance, Map.of("reason", "Не пришло"), "/api/finance/operations/{id}/reject", rejected)
                .andExpect(status().isOk());
        assertThat(balance(partner)).isEqualTo(500L);

        // Вывод 500 $, подтверждённый приглашённым: комиссия 50 $, партнёру — 2,50 $
        String withdrawal = postAs(finance, Map.of("amountKopecks", 50_000L, "txId", "tx-partner",
                        "proofKeys", List.of(PROOF_KEY), "tronAddress", TRON),
                "/api/finance/customers/{id}/withdrawal", meId(invited))
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        postAs(invited, null, "/api/wallet/operations/{id}/confirm", withdrawal).andExpect(status().isOk());
        assertThat(balance(partner)).isEqualTo(750L);
        postAs(finance, Map.of("amountKopecks", 50_000L, "txId", "0xTX-PARTNER",
                        "proofKeys", List.of(PROOF_KEY), "tronAddress", TRON),
                "/api/finance/customers/{id}/withdrawal", meId(invited)).andExpect(status().isConflict());
        assertThat(balance(invited)).isEqualTo(50_000L);
        assertThat(balance(partner)).isEqualTo(750L);

        JsonNode summary = getAs(partner, "/api/partner").andExpect(status().isOk()).json();
        assertThat(summary.get("earnedKopecks").asLong()).isEqualTo(750L);
        assertThat(summary.get("activeCount").asInt()).isEqualTo(1);
        assertThat(find(summary.get("referrals"), "name", "Приглашённый").get("earnedKopecks").asLong()).isEqualTo(750L);
        assertThat(find(summary.get("referrals"), "name", "Приглашённый").get("rewardsCount").asInt()).isEqualTo(2);
        assertThat(texts(summary.get("rewards"), "sourceType")).containsExactlyInAnyOrder("TOP_UP", "WITHDRAWAL");
        JsonNode topUpReward = find(summary.get("rewards"), "sourceType", "TOP_UP");
        assertThat(topUpReward.get("commissionKopecks").asLong()).isEqualTo(10_000L);
        assertThat(topUpReward.get("rewardKopecks").asLong()).isEqualTo(500L);
        assertThat(topUpReward.get("referralName").asText()).isEqualTo("Приглашённый");

        JsonNode reward = find(operations(partner), "publicId", topUpReward.get("publicId").asText());
        assertThat(reward.get("type").asText()).isEqualTo("REFERRAL_REWARD");
        assertThat(reward.at("/source/kind").asText()).isEqualTo("PARTNER_PROGRAM");
        assertThat(reward.get("subtitle").asText()).isEqualTo("Партнёрская доля · Приглашённый");
    }

    @Test
    void unknownInviteCodeAndFinanceManagerAreRejected() {
        getAs(null, "/api/public/partners/{code}", "NOPE0000").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Приглашение не найдено"));
        getAs(null, "/api/public/partners/{code}", "x".repeat(200)).andExpect(status().isNotFound());

        // Регистрация с несуществующим кодом проходит, просто без партнёра
        String customer = register(uniqueEmail("bad-code"), "Без партнёра", Role.CUSTOMER, "NOPE0000");
        getAs(customer, "/api/partner").andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));

        getAs(creator(), "/api/partner").andExpect(status().isOk());
        postAs(staff(Role.FINANCE_MANAGER), null, "/api/partner").andExpect(status().isForbidden());
    }

    @Test
    void firstLoginShowsPartnerMenuWithoutEnrollmentAndJoiningDoesNotDuplicateIt() {
        for (String token : List.of(creator(), customer(), staff(Role.ADMIN), staff(Role.SUPER_ADMIN))) {
            checkPartnerTab(token);
            getAs(token, "/api/partner").andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));
            postAs(token, null, "/api/partner").andExpect(status().isOk()).andExpect(jsonPath("$.active").value(true));
            checkPartnerTab(token);
        }
        String manager = staff(Role.FINANCE_MANAGER);
        getAs(manager, "/api/auth/me").andExpect(status().isOk())
                .andExpect(jsonPath("$.tabs[?(@.key == 'REFERRAL')]").isEmpty());
        getAs(manager, "/api/partner").andExpect(status().isForbidden());
        postAs(manager, null, "/api/partner").andExpect(status().isForbidden());
    }

    private void checkPartnerTab(String token) {
        JsonNode tabs = getAs(token, "/api/auth/me").andExpect(status().isOk()).json().required("tabs");
        assertThat(texts(tabs, "key")).containsOnlyOnce("REFERRAL");
        JsonNode entry = find(tabs, "key", "REFERRAL");
        assertThat(entry.required("path").asText()).isEqualTo("/app/referral");
        assertThat(entry.required("label").asText()).isEqualTo("Партнёрская программа");
    }

    @Test
    void topUpCannotPayTwiceUnderAnotherSpellingOrAnotherAccount() {
        String owner = customer();
        String code = postAs(owner, null, "/api/partner").json().required("code").asText();
        String finance = staff(Role.FINANCE_MANAGER);
        String first = register(uniqueEmail("paid"), "Первый", Role.CUSTOMER, code);
        String other = register(uniqueEmail("other"), "Второй", Role.CUSTOMER, code);
        String hash = "ab" + "42".repeat(31);
        String original = paid(first, "0X" + hash.toUpperCase());
        String duplicate = paid(other, hash);
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", original).andExpect(status().isOk());
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", duplicate).andExpect(status().isConflict());
        postAs(superAdmin(), Map.of("amountKopecks", 100_000L, "txId", hash),
                "/api/superadmin/users/{id}/wallet-credit", meId(other)).andExpect(status().isConflict());
        assertThat(balance(first)).isEqualTo(100_000L);
        assertThat(balance(other)).isZero();
        assertThat(balance(owner)).isEqualTo(500L);
        JsonNode profile = getAs(owner, "/api/partner").json();
        assertThat(profile.required("activeCount").asInt()).isOne();
        assertThat(profile.required("rewards")).hasSize(1);
    }

    private String paid(String user, String hash) {
        String id = postAs(user, Map.of("amountKopecks", 100_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        postAs(user, Map.of("txId", hash, "proofKeys", List.of(PROOF_KEY)), "/api/wallet/top-ups/{id}/paid", id)
                .andExpect(status().isOk());
        return id;
    }

    @Test
    void thirdDistinctTopUpOpensNewRateOnlyForFollowingTransactions() {
        String owner = creator();
        String code = postAs(owner, null, "/api/partner").andExpect(status().isOk()).json().get("code").asText();
        String finance = staff(Role.FINANCE_MANAGER);
        String third = null;
        for (int i = 0; i < 3; i++) {
            third = register(uniqueEmail("adv"), "Рекламодатель", Role.CUSTOMER, code);
            confirm(100_000, third, finance);
        }
        JsonNode profile = getAs(owner, "/api/partner").andExpect(status().isOk()).json();
        assertThat(profile.get("activeCount").asInt()).isEqualTo(3);
        assertThat(profile.at("/groups/0/rateBps").asInt()).isEqualTo(500);
        assertThat(profile.at("/groups/1/rateBps").asInt()).isEqualTo(750);
        assertThat(profile.get("earnedKopecks").asLong()).isEqualTo(1500L);
        confirm(100_000, third, finance);
        JsonNode updated = getAs(owner, "/api/partner").json();
        assertThat(updated.at("/rewards/0/rateBps").asInt()).isEqualTo(750);
        assertThat(updated.at("/rewards/1/rateBps").asInt()).isEqualTo(500);
        assertThat(updated.get("activeCount").asInt()).isEqualTo(3);
        assertThat(updated.get("earnedKopecks").asLong()).isEqualTo(2250);
        assertThat(getAs(owner, "/api/earnings").json().get("balanceKopecks").asLong()).isEqualTo(2250);
    }

    @Test
    void partnerCreatedByPreviousServerDuringRolloutKeepsAdvertiserRate() {
        String partner = customer();
        String code = "OLDV72AA";
        jdbc.update("insert into partner(user_id,code,created_at) values (?, ?, now())", meId(partner), code);
        String invited = register(uniqueEmail("old-adv"), "Рекламодатель", Role.CUSTOMER, code);
        confirm(100_000, invited, staff(Role.FINANCE_MANAGER));

        JsonNode profile = getAs(partner, "/api/partner").andExpect(status().isOk()).json();
        assertThat(profile.at("/groups/1/legacy").asBoolean()).isTrue();
        assertThat(profile.at("/groups/1/rateBps").asInt()).isEqualTo(1000);
        assertThat(profile.at("/groups/0/rateBps").asInt()).isEqualTo(500);
        assertThat(balance(partner)).isEqualTo(1000L);
    }

    private void confirm(long amount, String customer, String finance) {
        String id = postAs(customer, Map.of("amountKopecks", amount), "/api/wallet/top-ups")
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", id).andExpect(status().isOk());
    }
}
