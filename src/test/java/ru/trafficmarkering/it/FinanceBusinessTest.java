package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.transfer.TransferService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Кабинет менеджера финансов: кошельки заказчиков, выводы заказчикам, выплаты креаторам, общий журнал операций */
class FinanceBusinessTest extends CustomerMoneySupport {

    @Autowired
    private TransferService transferService;

    @Test
    void financeWithdrawsFromCustomerWalletAndCustomerConfirmsReceipt() {
        String customer = fundedCustomer(500_000L);
        long customerId = meId(customer);
        String finance = staff(Role.FINANCE_MANAGER);

        JsonNode sent = postAs(finance, withdrawal(200_000L, "по заявке в чате"),
                "/api/finance/customers/{id}/withdrawal", customerId)
                .andExpect(status().isCreated())
                .json();
        String publicId = sent.at("/transaction/publicId").asText();
        assertThat(sent.at("/transaction/type").asText()).isEqualTo("WITHDRAWAL");
        assertThat(sent.at("/transaction/status").asText()).isEqualTo("SENT");
        assertThat(sent.at("/transaction/amountKopecks").asLong()).isEqualTo(-200_000L);
        assertThat(sent.at("/transaction/balanceAfterKopecks").asLong()).isEqualTo(300_000L);
        assertThat(sent.at("/transaction/comment").asText()).isEqualTo("по заявке в чате");
        assertThat(sent.at("/transaction/destination/kind").asText()).isEqualTo("TRON");
        // Комиссия с вывода удерживается из суммы
        assertThat(sent.at("/transfer/commissionKopecks").asLong()).isEqualTo(20_000L);
        assertThat(sent.at("/transfer/transferKopecks").asLong()).isEqualTo(180_000L);
        assertThat(sent.at("/transfer/tronAddress").asText()).isEqualTo(TRON);
        assertThat(sent.at("/transfer/txId").asText()).isEqualTo("tx-withdrawal-200000");
        assertThat(balance(customer)).isEqualTo(300_000L);

        postAs(customer, null, "/api/wallet/operations/{id}/confirm", publicId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.transfer.confirmedAt").isNotEmpty());
        postAs(customer, null, "/api/wallet/operations/{id}/confirm", publicId)
                .andExpect(status().isConflict());
        // Чужой вывод не подтвердить
        postAs(customer(), null, "/api/wallet/operations/{id}/confirm", publicId)
                .andExpect(status().isNotFound());

        // Журнал операций у финансиста: фильтр по заказчику, типу и статусу
        JsonNode filtered = getAs(finance, "/api/finance/operations?userId={id}&type=WITHDRAWAL&status=CONFIRMED", customerId)
                .andExpect(status().isOk())
                .json();
        assertThat(filtered).hasSize(1);
        assertThat(filtered.get(0).get("publicId").asText()).isEqualTo(publicId);
        JsonNode all = getAs(finance, "/api/finance/operations?userId={id}", customerId).andExpect(status().isOk()).json();
        assertThat(texts(all, "type")).containsExactlyInAnyOrder("ADMIN_CREDIT", "WITHDRAWAL");
        getAs(finance, "/api/finance/operations/{id}", publicId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transfer.ownerId").value(customerId))
                .andExpect(jsonPath("$.transaction.status").value("CONFIRMED"));
        getAs(finance, "/api/finance/operations/{id}", "NO-SUCH-OP").andExpect(status().isNotFound());
    }

    @Test
    void withdrawalNeedsFreeMoneyAndValidRequest() {
        String customer = fundedCustomer(100_000L);
        long customerId = meId(customer);
        String finance = staff(Role.FINANCE_MANAGER);

        postAs(finance, withdrawal(100_001L, null), "/api/finance/customers/{id}/withdrawal", customerId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("Свободных средств не хватает")));

        Map<String, Object> badAddress = withdrawal(10_000L, null);
        badAddress.put("tronAddress", "0xNotTron");
        postAs(finance, badAddress, "/api/finance/customers/{id}/withdrawal", customerId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("TRON")));

        Map<String, Object> noProofs = withdrawal(10_000L, null);
        noProofs.put("proofKeys", List.of());
        postAs(finance, noProofs, "/api/finance/customers/{id}/withdrawal", customerId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Приложите хотя бы один скриншот"));

        // Вывести можно только заказчику
        long creatorId = meId(creator());
        postAs(finance, withdrawal(10_000L, null), "/api/finance/customers/{id}/withdrawal", creatorId)
                .andExpect(status().isBadRequest());
        postAs(finance, withdrawal(10_000L, null), "/api/finance/customers/{id}/withdrawal", Long.MAX_VALUE)
                .andExpect(status().isNotFound());

        assertThat(balance(customer)).isEqualTo(100_000L);
    }

    @Test
    void rejectedWithdrawalReturnsMoneyToWallet() {
        String customer = fundedCustomer(300_000L);
        long customerId = meId(customer);
        String finance = staff(Role.FINANCE_MANAGER);
        String publicId = postAs(finance, withdrawal(120_000L, null), "/api/finance/customers/{id}/withdrawal", customerId)
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        assertThat(balance(customer)).isEqualTo(180_000L);

        postAs(finance, Map.of("reason", "Ошибка в адресе"), "/api/finance/operations/{id}/reject", publicId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("REJECTED"))
                .andExpect(jsonPath("$.transfer.rejectReason").value("Ошибка в адресе"));

        assertThat(balance(customer)).isEqualTo(300_000L);
        // Отклонённый вывод заказчик уже не подтверждает
        postAs(customer, null, "/api/wallet/operations/{id}/confirm", publicId)
                .andExpect(status().isConflict());
    }

    @Test
    void overdueWithdrawalExpiresAndCanStillBeRejected() {
        String customer = fundedCustomer(200_000L);
        long customerId = meId(customer);
        String finance = staff(Role.FINANCE_MANAGER);
        String publicId = postAs(finance, withdrawal(50_000L, null), "/api/finance/customers/{id}/withdrawal", customerId)
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        jdbc.update("update transfer set expires_at = now() - interval '1 minute' where transaction_id = "
                + "(select id from wallet_transaction where public_id = ?)", publicId);

        // Время на подтверждение вышло
        postAs(customer, null, "/api/wallet/operations/{id}/confirm", publicId)
                .andExpect(status().isConflict());

        transferService.expireOverdue();
        getAs(customer, "/api/wallet/operations/{id}", publicId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("EXPIRED"));
        // Просроченный вывод деньги не вернул: они так и числятся отправленными
        assertThat(balance(customer)).isEqualTo(150_000L);

        postAs(finance, Map.of("reason", "USDT не дошли"), "/api/finance/operations/{id}/reject", publicId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("REJECTED"));
        assertThat(balance(customer)).isEqualTo(200_000L);
    }

    @Test
    void financeSendsCreatorPayoutOrRejectsIt() {
        String creator = creator();
        long creatorId = meId(creator);
        String finance = staff(Role.FINANCE_MANAGER);
        credit(creatorId, 400_000L);

        String first = requestPayout(creator, 150_000L);
        String second = requestPayout(creator, 100_000L);

        JsonNode payouts = getAs(finance, "/api/finance/payouts").andExpect(status().isOk()).json();
        assertThat(find(payouts, "publicId", first).get("status").asText()).isEqualTo("PENDING");
        assertThat(find(payouts, "publicId", second).get("status").asText()).isEqualTo("PENDING");

        String claimedAt = postAs(finance, null, "/api/finance/payouts/{id}/claim", first)
                .andExpect(status().isOk()).json().at("/transfer/claimedAt").asText();
        postAs(finance, Map.of("txId", "tx-payout", "proofKeys", List.of(), "claimedAt", claimedAt),
                "/api/finance/payouts/{id}/sent", first).andExpect(status().isBadRequest());
        JsonNode sent = postAs(finance, Map.of("txId", " tx-payout ", "proofKeys", List.of(PROOF_KEY),
                        "comment", "отправлено", "claimedAt", claimedAt),
                "/api/finance/payouts/{id}/sent", first)
                .andExpect(status().isOk())
                .json();
        assertThat(sent.at("/transaction/status").asText()).isEqualTo("SENT");
        assertThat(sent.at("/transfer/txId").asText()).isEqualTo("tx-payout");
        assertThat(sent.at("/transfer/financeComment").asText()).isEqualTo("отправлено");
        assertThat(sent.at("/transfer/transferKopecks").asLong()).isEqualTo(134_450L);
        postAs(finance, Map.of("txId", "again", "proofKeys", List.of(PROOF_KEY), "claimedAt", claimedAt),
                "/api/finance/payouts/{id}/sent", first)
                .andExpect(status().isConflict());

        JsonNode rejected = postAs(finance, Map.of("reason", "Кошелёк заблокирован"), "/api/finance/operations/{id}/reject", second)
                .andExpect(status().isOk())
                .json();
        assertThat(rejected.at("/transaction/status").asText()).isEqualTo("REJECTED");

        // Отклонённая выплата вернулась креатору: остаток после последней проводки — 400 000 − 150 000
        JsonNode creatorOps = getAs(finance, "/api/finance/operations?userId={id}&type=PAYOUT", creatorId)
                .andExpect(status().isOk())
                .json();
        assertThat(texts(creatorOps, "status")).containsExactlyInAnyOrder("SENT", "REJECTED");
        JsonNode creditOps = getAs(finance, "/api/finance/operations?userId={id}&type=ADMIN_CREDIT", creatorId)
                .andExpect(status().isOk())
                .json();
        assertThat(creditOps.get(0).at("/destination/kind").asText()).isEqualTo("CREATOR_WALLET");

        // У креатора нет кошелька заказчика
        getAs(finance, "/api/finance/customers/{id}", creatorId)
                .andExpect(status().isBadRequest());
    }

    @Test
    void payoutEndpointsRejectOtherOperationKinds() {
        String customer = fundedCustomer(MIN_BUDGET);
        String finance = staff(Role.FINANCE_MANAGER);
        String topUp = postAs(customer, Map.of("amountKopecks", 10_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();

        postAs(finance, Map.of("txId", "tx", "proofKeys", List.of(PROOF_KEY)), "/api/finance/payouts/{id}/sent", topUp)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Это не заявка на выплату"));

        // Резерв под объявление — внутренняя проводка без перевода: ни отклонить, ни подтвердить
        activeCampaign(customer, "Внутренняя проводка", MIN_BUDGET);
        String allocation = find(operations(customer), "type", "ALLOCATION").get("publicId").asText();
        postAs(finance, Map.of("reason", "нет"), "/api/finance/operations/{id}/reject", allocation)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("внутренняя операция")));
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", allocation)
                .andExpect(status().isBadRequest());

        // Весь остаток ушёл в резерв объявления — выводить нечего
        postAs(finance, withdrawal(1_000L, null), "/api/finance/customers/{id}/withdrawal", meId(customer))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("Свободных средств не хватает")));
    }

    @Test
    void financeSeesCustomerWalletsWithCampaignTotals() {
        String customer = fundedCustomer(3 * MIN_BUDGET);
        long customerId = meId(customer);
        String finance = staff(Role.FINANCE_MANAGER);
        activeCampaign(customer, "Бюджет в резерве", 2 * MIN_BUDGET);

        JsonNode one = getAs(finance, "/api/finance/customers/{id}", customerId).andExpect(status().isOk()).json();
        assertThat(one.get("balanceKopecks").asLong()).isEqualTo(MIN_BUDGET);
        assertThat(one.get("allocatedKopecks").asLong()).isEqualTo(2 * MIN_BUDGET);
        assertThat(one.get("spentKopecks").asLong()).isZero();
        assertThat(one.get("commissionPercent").decimalValue()).isEqualByComparingTo("10");

        JsonNode all = getAs(finance, "/api/finance/customers").andExpect(status().isOk()).json();
        JsonNode mine = find(all, "userId", String.valueOf(customerId));
        assertThat(mine).isNotNull();
        assertThat(mine.get("balanceKopecks").asLong()).isEqualTo(MIN_BUDGET);
        assertThat(mine.get("allocatedKopecks").asLong()).isEqualTo(2 * MIN_BUDGET);

        getAs(finance, "/api/finance/customers/{id}", Long.MAX_VALUE).andExpect(status().isNotFound());
    }

    private String requestPayout(String creator, long amountKopecks) {
        return postAs(creator, Map.of("network", "TRC20", "walletAddress", TRON, "amountKopecks", amountKopecks,
                        "expectedTransferKopecks", amountKopecks - (amountKopecks + 5) / 10 - 550), "/api/earnings/payouts")
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
    }

    private static Map<String, Object> withdrawal(long amountKopecks, String comment) {
        Map<String, Object> body = new HashMap<>();
        body.put("amountKopecks", amountKopecks);
        body.put("txId", "tx-withdrawal-" + amountKopecks);
        body.put("proofKeys", List.of(PROOF_KEY));
        body.put("tronAddress", TRON);
        if (comment != null) {
            body.put("comment", comment);
        }
        return body;
    }
}
