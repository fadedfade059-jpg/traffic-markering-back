package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.task.EarningsCreditTask;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Начисление после 120 часов с одобрения и заявка на выплату через финансиста.
 */
class EarningsBusinessTest extends CreatorFlowSupport {

    @Autowired
    private EarningsCreditTask earningsCreditTask;

    @Test
    void holdStartsAtApprovalEvenWhenEvidenceIsOlderAndRepeatedCreditIsIdempotent() {
        Actor customer = fundedCustomer(FUNDS);
        Actor creator = newCreator();
        UUID work = submittedApplication(creator, launchCampaign(customer));
        decide(customer, work, "APPROVED", null).andExpect(status().isOk());
        postViews(work, 2_000L, null).andExpect(status().isOk());
        ageSnapshots(work, Duration.ofDays(12));
        jdbc.update("update application set moderated_at=now()-interval '119 hours 59 minutes' where id=?", work);
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(longColumn("select credited_kopecks from application where id = ?", work)).isZero();
        jdbc.update("update application set moderated_at=null where id=?", work);
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(longColumn("select credited_kopecks from application where id = ?", work)).isZero();
        jdbc.update("update application set moderated_at=now()-interval '120 hours' where id=?", work);
        for (int attempt = 0; attempt < 2; attempt++) {
            postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        }
        assertThat(longColumn("select credited_kopecks from application where id = ?", work)).isEqualTo(20_000L);
        assertThat(getAs(creator.token(), "/api/earnings").json().path("balanceKopecks").asLong()).isEqualTo(20_000L);
    }

    private static Map<String, Object> tronPayout(long amount, String address) {
        return Map.of("network", "TRC20", "walletAddress", address, "amountKopecks", amount,
                "expectedTransferKopecks", amount - (amount + 5) / 10 - 550);
    }

    @Test
    void earningsMatureIntoWalletAndCreatorWithdraws() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());
        postViews(applicationId, 30_000L, null).andExpect(status().isOk());

        // Просмотры только что сняты — в кошелёк ещё рано
        earningsCreditTask.process();
        JsonNode fresh = getAs(creator.token(), "/api/earnings").andExpect(status().isOk()).json();
        assertThat(fresh.get("balanceKopecks").asLong()).isZero();
        assertThat(fresh.get("pendingKopecks").asLong()).isEqualTo(300_000L);
        assertThat(fresh.get("payoutAvailable").asBoolean()).isFalse();
        assertThat(fresh.get("commissionPercent").asInt()).isEqualTo(10);

        // Замер отлежал неделю, а с тех пор просмотров стало больше: в кошелёк уходит созревшее
        ageApprovedWork(applicationId, Duration.ofDays(8));
        postViews(applicationId, 40_000L, null).andExpect(status().isOk());
        earningsCreditTask.process();

        JsonNode wallet = getAs(creator.token(), "/api/earnings").andExpect(status().isOk()).json();
        assertThat(wallet.get("balanceKopecks").asLong()).isEqualTo(300_000L);
        assertThat(wallet.get("earnedKopecks").asLong()).isEqualTo(300_000L);
        assertThat(wallet.get("pendingKopecks").asLong()).isEqualTo(100_000L);
        assertThat(wallet.get("payoutAvailable").asBoolean()).isTrue();
        assertThat(myApplication(creator, applicationId).get("creditedKopecks").asLong()).isEqualTo(300_000L);

        JsonNode operations = getAs(creator.token(), "/api/earnings/operations").andExpect(status().isOk()).json();
        assertThat(operations).hasSize(1);
        assertThat(operations.get(0).get("type").asText()).isEqualTo("EARNING");
        assertThat(operations.get(0).get("amountKopecks").asLong()).isEqualTo(300_000L);
        String earningId = operations.get(0).get("publicId").asText();
        getAs(creator.token(), "/api/earnings/operations/{id}", earningId).andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.type").value("EARNING"))
                .andExpect(jsonPath("$.transaction.balanceAfterKopecks").value(300_000));
        // Чужую операцию не видно
        getAs(newCreator().token(), "/api/earnings/operations/{id}", earningId).andExpect(status().isNotFound());

        // Вывод: адрес TRON проверяется, больше баланса не вывести
        postAs(creator.token(), tronPayout(100_000L, "0xNotTron"), "/api/earnings/payouts")
                .andExpect(status().isBadRequest());
        postAs(creator.token(), tronPayout(300_001L, TRON), "/api/earnings/payouts")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(startsWith("Свободных средств не хватает")));
        postAs(creator.token(), tronPayout(0L, TRON), "/api/earnings/payouts")
                .andExpect(status().isBadRequest());
        // Из кошелька выводится не меньше 10 $
        postAs(creator.token(), tronPayout(999L, TRON), "/api/earnings/payouts")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Минимальная сумма вывода")));
        assertThat(getAs(creator.token(), "/api/earnings").json().get("minPayoutKopecks").asLong()).isEqualTo(1_000L);
        // Подтвердить получение нельзя, пока финансист не отправил; а на сам EARNING — не заявка
        postAs(creator.token(), null, "/api/earnings/payouts/{id}/confirm", earningId)
                .andExpect(status().isBadRequest());

        JsonNode payout = postAs(creator.token(), tronPayout(200_000L, " " + TRON + " "),
                "/api/earnings/payouts").andExpect(status().isCreated()).json();
        String payoutId = payout.at("/transaction/publicId").asText();
        assertThat(payout.at("/transaction/status").asText()).isEqualTo("PENDING");
        assertThat(payout.at("/transfer/tronAddress").asText()).isEqualTo(TRON);
        assertThat(payout.at("/transfer/commissionKopecks").asLong()).isEqualTo(20_000L);
        JsonNode reserved = getAs(creator.token(), "/api/earnings").andExpect(status().isOk()).json();
        assertThat(reserved.get("balanceKopecks").asLong()).isEqualTo(100_000L);
        assertThat(reserved.get("reservedKopecks").asLong()).isEqualTo(200_000L);

        postAs(creator.token(), null, "/api/earnings/payouts/{id}/confirm", payoutId).andExpect(status().isConflict());
        postAs(creator.token(), null, "/api/earnings/payouts/{id}/cancel", payoutId).andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("CANCELLED"));
        postAs(creator.token(), null, "/api/earnings/payouts/{id}/cancel", payoutId).andExpect(status().isConflict());
        assertThat(getAs(creator.token(), "/api/earnings").json().get("balanceKopecks").asLong()).isEqualTo(300_000L);

        // Вторая заявка: финансист отправил, креатор подтвердил получение
        String secondId = postAs(creator.token(), tronPayout(250_000L, TRON),
                "/api/earnings/payouts").andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        Actor finance = newStaff(Role.FINANCE_MANAGER);
        String claimedAt = postAs(finance.token(), null, "/api/finance/payouts/{id}/claim", secondId)
                .andExpect(status().isOk()).json().at("/transfer/claimedAt").asText();
        postAs(finance.token(), Map.of("txId", "tron-tx-1", "proofKeys", List.of("transfer-proofs/receipt.png"),
                        "claimedAt", claimedAt),
                "/api/finance/payouts/{id}/sent", secondId).andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("SENT"));
        postAs(creator.token(), null, "/api/earnings/payouts/{id}/cancel", secondId).andExpect(status().isConflict());
        postAs(newCreator().token(), null, "/api/earnings/payouts/{id}/confirm", secondId)
                .andExpect(status().isNotFound());
        postAs(creator.token(), null, "/api/earnings/payouts/{id}/confirm", secondId).andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.transfer.txId").value("tron-tx-1"));

        JsonNode paid = getAs(creator.token(), "/api/earnings").andExpect(status().isOk()).json();
        assertThat(paid.get("balanceKopecks").asLong()).isEqualTo(50_000L);
        assertThat(paid.get("paidOutKopecks").asLong()).isEqualTo(250_000L);
        assertThat(paid.get("reservedKopecks").asLong()).isZero();
        assertThat(getAs(creator.token(), "/api/earnings/operations").json()).hasSize(3);
        getAs(creator.token(), "/api/earnings/operations/{id}", "NOPE0000").andExpect(status().isNotFound());
    }

    @Test
    void previousCreditsCannotFundAnotherVideoWhenOldAccrualsAreStillInTheQueue() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaign = launchCampaign(customer, Map.of("ratePerThousandKopecks", BUDGET / 2));
        UUID early = submittedApplication(newCreator(), campaign);
        UUID late = submittedApplication(newCreator(), campaign);
        decide(customer, late, "APPROVED", null).andExpect(status().isOk());
        for (UUID id : List.of(early, late)) {
            postViews(id, 2_000L, null).andExpect(status().isOk());
            ageApprovedWork(id, Duration.ofDays(8));
        }
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(longColumn("select credited_kopecks from application where id = ?", late)).isEqualTo(BUDGET);

        // Состояние до исправления: одобрение ранней заявки заняло половину уже выплаченного бюджета.
        jdbc.update("""
                update application set status = 'APPROVED', accrued_kopecks = ?, payout_reduction_percent = 50,
                       payout_reduction_reason = 'Без звука', payout_reduction_prior_credits_kopecks = 0 where id = ?
                """, BUDGET / 2, early);
        jdbc.update("update application set accrued_kopecks = ? where id = ?", BUDGET / 2, late);
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());

        assertThat(longColumn("select accrued_kopecks from application where id = ?", early)).isZero();
        assertThat(longColumn("select credited_kopecks from application where id = ?", early)).isZero();
        assertThat(longColumn("select accrued_kopecks from application where id = ?", late)).isEqualTo(BUDGET);
        assertThat(longColumn("select credited_kopecks from application where id = ?", late)).isEqualTo(BUDGET);
        assertThat(longColumn("select sum(amount_kopecks) from wallet_transaction "
                + "where campaign_id = ? and type = 'EARNING'", campaign)).isEqualTo(BUDGET);
        assertThat(longColumn("select spent_kopecks from campaign where id = ?", campaign)).isEqualTo(BUDGET);
    }

    @Test
    void loweringBudgetCannotRefundPreviouslyPaidMoneyWhenHistoricalSpentIsStale() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaign = launchCampaign(customer);
        UUID work = submittedApplication(newCreator(), campaign);
        decide(customer, work, "APPROVED", null).andExpect(status().isOk());
        postViews(work, 1_000L, null).andExpect(status().isOk());
        ageApprovedWork(work, Duration.ofDays(8));
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(longColumn("select credited_kopecks from application where id = ?", work)).isEqualTo(RATE);

        // Старый пересчёт после отклонения обнулил и резерв уже оплаченной работы.
        jdbc.update("update application set status = 'REJECTED', accrued_kopecks = 0 where id = ?", work);
        jdbc.update("update campaign set spent_kopecks = 0 where id = ?", campaign);
        Map<String, Object> body = campaignFields();
        body.put("budgetKopecks", 0L);
        putAs(customer.token(), body, "/api/campaigns/{id}", campaign).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(startsWith("Бюджет нельзя опустить ниже")));
        assertThat(longColumn("select budget_kopecks from campaign where id = ?", campaign)).isEqualTo(BUDGET);
        assertThat(longColumn("select balance_kopecks from wallet where user_id = ?", customer.id()))
                .isEqualTo(FUNDS - BUDGET);
        assertThat(longColumn("select count(*) from wallet_transaction where campaign_id = ? and type = 'RELEASE'",
                campaign)).isZero();
    }

    @Test
    void holdWindowAndMinimumViewsHoldMoney() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());
        postViews(applicationId, 2_000L, null).andExpect(status().isOk());
        ageApprovedWork(applicationId, Duration.ofDays(8));

        // Порога в объявлении нет: созревшие 200 $ сразу уходят в кошелёк
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        assertThat(getAs(creator.token(), "/api/earnings").json().get("balanceKopecks").asLong()).isEqualTo(20_000L);

        // Начислено 600 $, но созрели только 200 $ недельной давности
        postViews(applicationId, 6_000L, null).andExpect(status().isOk());
        postAs(SERVICE_TOKEN, null, "/api/tech/earnings/credit").andExpect(status().isOk());
        JsonNode wallet = getAs(creator.token(), "/api/earnings").json();
        assertThat(wallet.get("balanceKopecks").asLong()).isEqualTo(20_000L);
        assertThat(wallet.get("pendingKopecks").asLong()).isEqualTo(40_000L);

        // Объявление платит только с 10 000 просмотров на ролик
        UUID strict = launchCampaign(customer, Map.of("minPaidViews", 10_000L));
        UUID small = submittedApplication(creator, strict);
        decide(customer, small, "APPROVED", null).andExpect(status().isOk());
        postViews(small, 9_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.accruedKopecks").value(0));
        postViews(small, 10_000L, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.accruedKopecks").value(100_000));
    }

    @Test
    void blockedCreatorKeepsNothingFlowingAndCannotWithdraw() {
        Actor customer = fundedCustomer(FUNDS);
        UUID campaignId = launchCampaign(customer);
        Actor creator = newCreator();
        UUID applicationId = submittedApplication(creator, campaignId);
        decide(customer, applicationId, "APPROVED", null).andExpect(status().isOk());
        postViews(applicationId, 10_000L, null).andExpect(status().isOk());
        ageApprovedWork(applicationId, Duration.ofDays(8));

        Actor admin = newStaff(Role.ADMIN);
        patchAs(admin.token(), Map.of("trustLevel", "BLOCKED"), "/api/admin/fraud/creators/{id}/trust", creator.id())
                .andExpect(status().isOk());
        earningsCreditTask.process();

        JsonNode wallet = getAs(creator.token(), "/api/earnings").andExpect(status().isOk()).json();
        assertThat(wallet.get("balanceKopecks").asLong()).isZero();
        assertThat(wallet.get("pendingKopecks").asLong()).isZero();
        assertThat(wallet.get("payoutAvailable").asBoolean()).isFalse();
        postAs(creator.token(), tronPayout(1_000L, TRON), "/api/earnings/payouts")
                .andExpect(status().isForbidden());

        // Разблокировали вручную до «ограничен»: каждый ролик теперь ждёт ручной проверки антифрода
        patchAs(admin.token(), Map.of("trustLevel", "RESTRICTED", "note", "Последний шанс"),
                "/api/admin/fraud/creators/{id}/trust", creator.id()).andExpect(status().isOk())
                .andExpect(jsonPath("$.trustLevel").value("RESTRICTED"))
                .andExpect(jsonPath("$.manual").value(true))
                .andExpect(jsonPath("$.note").value("Последний шанс"));
        earningsCreditTask.process();
        assertThat(getAs(creator.token(), "/api/earnings").json().get("balanceKopecks").asLong()).isZero();

        patchAs(admin.token(), Map.of("decision", "VERIFIED", "comment", "Смотрели статистику"),
                "/api/admin/fraud/applications/{id}/review", applicationId).andExpect(status().isOk())
                .andExpect(jsonPath("$.application.fraudStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.fraudReviewComment").value("Смотрели статистику"));
        earningsCreditTask.process();
        assertThat(getAs(creator.token(), "/api/earnings").json().get("balanceKopecks").asLong())
                .isEqualTo(100_000L);
    }

    @Test
    void earningsAreCreatorOnly() {
        Actor customer = fundedCustomer(1L);
        getAs(customer.token(), "/api/earnings").andExpect(status().isForbidden());
        postAs(customer.token(), tronPayout(1_000L, TRON), "/api/earnings/payouts")
                .andExpect(status().isForbidden());
        getAs(null, "/api/earnings/operations").andExpect(status().is4xxClientError());
        // Начисление вручную — только сервису и админам
        postAs(newCreator().token(), null, "/api/tech/earnings/credit").andExpect(status().isForbidden());
        postAs(newStaff(Role.ADMIN).token(), null, "/api/tech/earnings/credit").andExpect(status().isOk())
                .andExpect(jsonPath("$.credited").isNumber());
    }
}
