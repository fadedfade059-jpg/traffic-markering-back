package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.transfer.TransferService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PromoTopUpBusinessTest extends CustomerMoneySupport {
    private static final String REQUESTS = "/api/wallet/top-ups";
    private static final String CONFIRM = "/api/finance/top-ups/{id}/confirm";
    private static final long AMOUNT = 100_000L;
    private static final long STANDARD = 10_000L;

    @Autowired private TransferService transfers;

    @Test
    void firstConfirmationWaivesCommissionOnlyOnceAndDoesNotInventPartnerIncome() {
        String code = promo(null);
        String partner = customer();
        String customer = invitedBy(partner);
        String finance = staff(Role.FINANCE_MANAGER);
        apply(customer, code).andExpect(status().isOk());

        // Старая котировка не оставляет ни заявки, ни занятой скидки.
        request(customer, STANDARD).andExpect(status().isConflict());
        request(customer, -1L).andExpect(status().isBadRequest());
        assertThat(operations(customer)).isEmpty();
        String first = quoted(customer, 0L);
        assertThat(balance(customer)).isZero();
        markPaid(customer, first);
        postAs(customer, Map.of("amountKopecks", AMOUNT), REQUESTS).andExpect(status().isConflict());
        JsonNode confirmed = postAs(finance, null, CONFIRM, first).andExpect(status().isOk()).json();
        assertThat(confirmed.at("/transaction/status").asText()).isEqualTo("CONFIRMED");
        assertThat(confirmed.required("transfer").required("commissionKopecks").longValue()).isZero();
        assertThat(balance(customer)).isEqualTo(AMOUNT);
        assertThat(balance(partner)).isZero();
        assertThat(getAs(partner, "/api/partner").json().required("rewards")).isEmpty();

        request(customer, 0L).andExpect(status().isConflict());
        String second = quoted(customer, STANDARD);
        postAs(finance, null, CONFIRM, second).andExpect(status().isOk());
        assertThat(balance(customer)).isEqualTo(2 * AMOUNT);
        assertThat(balance(partner)).isEqualTo(500L);
        assertThat(operations(customer)).hasSize(2);
        assertThat(detail(customer, first).required("commissionKopecks").asLong()).isZero();
    }

    @Test
    void individualCapReducesOnlyTheCommissionActuallyPaidAndShared() {
        String code = promo(2_700L);
        String partner = customer();
        String customer = invitedBy(partner);
        String finance = staff(Role.FINANCE_MANAGER);
        apply(customer, code).andExpect(status().isOk());
        String first = quoted(customer, 7_300L);
        postAs(finance, null, CONFIRM, first).andExpect(status().isOk());
        postAs(finance, null, CONFIRM, first).andExpect(status().isConflict());
        assertThat(balance(customer)).isEqualTo(AMOUNT);
        assertThat(balance(partner)).isEqualTo(365L);
        JsonNode awards = getAs(partner, "/api/partner").andExpect(status().isOk()).json().required("rewards");
        assertThat(awards).hasSize(1);
        assertThat(awards.required(0).required("commissionKopecks").asLong()).isEqualTo(7_300L);
        assertThat(awards.required(0).required("rewardKopecks").asLong()).isEqualTo(365L);
    }

    @Test
    void expiryReturnsTheDiscountButCannotDuplicateTheReplacementReservation() {
        String code = promo(null);
        String customer = customer();
        String finance = staff(Role.FINANCE_MANAGER);
        apply(customer, code).andExpect(status().isOk());
        String cancelled = quoted(customer, 0L);
        postAs(customer, null, REQUESTS + "/{id}/cancel", cancelled).andExpect(status().isOk());

        String rejected = quoted(customer, 0L);
        markPaid(customer, rejected);
        reject(finance, rejected);
        String expired = quoted(customer, 0L);
        expire(expired);
        assertThat(balance(customer)).isZero();
        String retry = quoted(customer, 0L);
        postAs(finance, null, CONFIRM, expired).andExpect(status().isConflict());
        assertThat(balance(customer)).isZero();
        postAs(finance, null, CONFIRM, retry).andExpect(status().isOk());
        for (String id : List.of(cancelled, rejected, expired)) {
            postAs(finance, null, CONFIRM, id).andExpect(status().isConflict());
            assertThat(detail(customer, id).required("commissionKopecks").asLong()).isZero();
        }
        assertThat(balance(customer)).isEqualTo(AMOUNT);
    }

    @Test
    void activationRespectsOldRequestsAndDoesNotRepriceThem() {
        String code = promo(null);
        String customer = customer();
        String finance = staff(Role.FINANCE_MANAGER);
        String expired = quoted(customer, STANDARD);
        expire(expired);
        String current = quoted(customer, STANDARD);
        apply(customer, code).andExpect(status().isConflict());
        markPaid(customer, current);
        apply(customer, code).andExpect(status().isConflict());
        reject(finance, current);
        apply(customer, code).andExpect(status().isOk());
        quoted(customer, 0L);
        postAs(finance, null, CONFIRM, expired).andExpect(status().isConflict());
        for (String id : List.of(expired, current)) {
            assertThat(detail(customer, id).required("commissionKopecks").asLong()).isEqualTo(STANDARD);
        }
        assertThat(balance(customer)).isZero();
    }

    @Test
    void expiredTopUpCanBeConfirmedFirstAtItsOriginalPriceWithOrWithoutDiscount() {
        String finance = staff(Role.FINANCE_MANAGER);
        for (long originalFee : List.of(0L, STANDARD)) {
            String code = promo(null);
            String customer = customer();
            if (originalFee == 0L) apply(customer, code).andExpect(status().isOk());
            String expired = quoted(customer, originalFee);
            expire(expired);
            if (originalFee == STANDARD) apply(customer, code).andExpect(status().isOk());
            var confirmed = postAs(finance, null, CONFIRM, expired).andExpect(status().isOk()).json();
            assertThat(confirmed.required("transfer").required("commissionKopecks").asLong()).isEqualTo(originalFee);
            assertThat(confirmed.required("transfer").required("transferKopecks").asLong()).isEqualTo(AMOUNT + originalFee);
            assertThat(balance(customer)).isEqualTo(AMOUNT);
            quoted(customer, STANDARD);
        }
    }

    @Test
    void oldConfirmedReceiptPreventsNewFirstTopUpDiscount() {
        String code = promo(null);
        String customer = customer();
        String finance = staff(Role.FINANCE_MANAGER);
        String existing = quoted(customer, STANDARD);
        postAs(finance, null, CONFIRM, existing).andExpect(status().isOk());
        apply(customer, code).andExpect(status().isConflict());
        assertThat(detail(customer, existing).required("commissionKopecks").asLong()).isEqualTo(STANDARD);
        assertThat(balance(customer)).isEqualTo(AMOUNT);
        quoted(customer, STANDARD);
    }

    @Test
    void concurrentRequestsAndConfirmationsReserveAndCreditExactlyOnce() throws Exception {
        String code = promo(null);
        String customer = customer();
        String finance = staff(Role.FINANCE_MANAGER);
        apply(customer, code).andExpect(status().isOk());
        assertThat(race(() -> postAs(customer, Map.of("amountKopecks", AMOUNT), REQUESTS).status()))
                .containsExactlyInAnyOrder(201, 409);
        var requests = operations(customer);
        assertThat(requests).hasSize(1);
        String id = requests.getFirst().required("publicId").asText();
        assertThat(detail(customer, id).required("commissionKopecks").asLong()).isZero();
        assertThat(race(() -> postAs(finance, null, CONFIRM, id).status())).containsExactlyInAnyOrder(200, 409);
        assertThat(balance(customer)).isEqualTo(AMOUNT);
        quoted(customer, STANDARD);
    }

    private static List<Integer> race(IntSupplier call) throws Exception {
        var start = new CyclicBarrier(2);
        Callable<Integer> action = () -> {
            start.await(10, TimeUnit.SECONDS);
            return call.getAsInt();
        };
        var workers = Executors.newFixedThreadPool(2);
        try {
            var one = workers.submit(action);
            var two = workers.submit(action);
            return List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
    }

    private String invitedBy(String partner) {
        String referral = postAs(partner, null, "/api/partner").andExpect(status().isOk()).json().required("code").asText();
        return register(uniqueEmail("promo-client"), "Заказчик", Role.CUSTOMER, referral);
    }

    private String promo(Long cap) {
        String code = "IT" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> body = new HashMap<>(Map.of("code", code, "creators", false, "customers", true,
                "days", 10, "capKopecks", 500L));
        if (cap != null) body.put("customerCapKopecks", cap);
        postAs(superAdmin(), body, "/api/admin/promos").andExpect(status().isOk());
        return code;
    }

    private Resp apply(String token, String code) {
        return postAs(token, Map.of("code", code, "fromLink", false), "/api/promos/apply");
    }

    private Resp request(String token, long expectedFee) {
        return postAs(token, Map.of("amountKopecks", AMOUNT, "expectedCommissionKopecks", expectedFee), REQUESTS);
    }

    private String quoted(String token, long fee) {
        JsonNode created = request(token, fee).andExpect(status().isCreated()).json();
        JsonNode transfer = created.required("transfer");
        assertThat(transfer.required("commissionKopecks").asLong()).isEqualTo(fee);
        assertThat(transfer.required("transferKopecks").asLong()).isEqualTo(AMOUNT + fee);
        return created.required("transaction").required("publicId").asText();
    }

    private JsonNode detail(String token, String id) {
        return getAs(token, "/api/wallet/operations/{id}", id).andExpect(status().isOk()).json().required("transfer");
    }

    private void markPaid(String token, String id) {
        postAs(token, Map.of("proofKeys", List.of(PROOF_KEY)), REQUESTS + "/{id}/paid", id).andExpect(status().isOk());
    }

    private void reject(String finance, String id) {
        postAs(finance, Map.of("reason", "Не зачислено"), "/api/finance/operations/{id}/reject", id)
                .andExpect(status().isOk());
    }

    private void expire(String id) {
        jdbc.update("""
                update transfer set expires_at = now() - interval '1 minute'
                 where transaction_id = (select id from wallet_transaction where public_id = ?)
                """, id);
        transfers.expireOverdue();
        assertThat(jdbc.queryForObject("select status from wallet_transaction where public_id = ?", String.class, id))
                .isEqualTo("EXPIRED");
    }
}
