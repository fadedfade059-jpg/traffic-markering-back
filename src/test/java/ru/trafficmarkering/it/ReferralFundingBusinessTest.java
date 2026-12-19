package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.GetterTransfer;
import ru.trafficmarkering.repository.GetterWalletTransaction;
import ru.trafficmarkering.service.partner.ReferralFunding;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReferralFundingBusinessTest extends CustomerMoneySupport {
    @Autowired private ReferralFunding funding;
    @Autowired private GetterWalletTransaction transactions;
    @Autowired private GetterTransfer transfers;

    @Test
    void mixedWithdrawalsReuseOnlyRejectedReservesAndNeverPayOnManualCredits() {
        String finance = staff(Role.FINANCE_MANAGER);
        String user = fundedCustomer(10_000L);
        topUp(user, finance, 20_000L);

        String first = withdraw(user, finance, 18_000L);
        assertThat(base(first)).isZero();
        String second = withdraw(user, finance, 4_000L);
        confirm(user, second);
        assertThat(base(second)).isEqualTo(400L);

        postAs(finance, Map.of("reason", "Не отправлено"), "/api/finance/operations/{id}/reject", first)
                .andExpect(status().isOk());
        assertThat(base(first)).isZero();
        String mixed = withdraw(user, finance, 18_000L);
        confirm(user, mixed);
        assertThat(base(mixed)).isEqualTo(800L);

        String rest = withdraw(user, finance, 8_000L);
        confirm(user, rest);
        assertThat(base(rest)).isEqualTo(800L);
        assertThat(balance(user)).isZero();
    }

    @Test
    void legacyWithdrawalKeepsCommissionWhenOnlyExternalFundsWereAvailableAtTheTime() {
        String user = customer();
        String finance = staff(Role.FINANCE_MANAGER);
        topUp(user, finance, 20_000L);
        String legacy = withdraw(user, finance, 10_000L);
        // Старые выводы не фиксировали связь с источниками.
        jdbc.update("""
                delete from payout_funding where payout_id =
                    (select id from wallet_transaction where public_id = ?)
                """, legacy);
        credit(meId(user), 10_000L);
        confirm(user, legacy);
        assertThat(base(legacy)).isEqualTo(1_000L);
    }

    private long base(String id) {
        var transaction = transactions.getByPublicIdWithDetails(id).orElseThrow();
        var transfer = transfers.getByTransactionId(transaction.getId()).orElseThrow();
        return funding.eligibleCommission(transaction, transfer);
    }

    private void topUp(String user, String finance, long amount) {
        String id = postAs(user, Map.of("amountKopecks", amount), "/api/wallet/top-ups")
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", id).andExpect(status().isOk());
    }

    private String withdraw(String user, String finance, long amount) {
        return postAs(finance, Map.of("amountKopecks", amount, "txId", "it-withdraw-" + UUID.randomUUID(),
                        "proofKeys", List.of(PROOF_KEY), "tronAddress", TRON),
                "/api/finance/customers/{id}/withdrawal", meId(user))
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
    }

    private void confirm(String user, String id) {
        postAs(user, null, "/api/wallet/operations/{id}/confirm", id).andExpect(status().isOk());
    }
}
