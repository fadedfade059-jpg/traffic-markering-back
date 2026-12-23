package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Заявку берёт один финансист. Отмена и отметка перевода проверяются по актуальной версии назначения. */
class PayoutClaimBusinessTest extends CustomerMoneySupport {

    private static final String CLAIM = "/api/finance/payouts/{id}/claim";
    private static final String RELEASE = "/api/finance/payouts/{id}/release";
    private static final String SENT = "/api/finance/payouts/{id}/sent";
    private static final String CANCEL = "/api/earnings/payouts/{id}/cancel";
    private static final String REJECT = "/api/finance/operations/{id}/reject";

    @Test
    void onlyTheCurrentClaimCanSendOrRelease() {
        String creator = creator();
        credit(meId(creator), 10_000);
        String id = payout(creator);
        String finance = staff(Role.FINANCE_MANAGER);
        String boss = superAdmin();
        postAs(creator, null, CLAIM, id).andExpect(status().isForbidden());
        getAs(creator, "/api/finance/payout-bot").andExpect(status().isForbidden());
        getAs(finance, "/api/finance/payout-bot").andExpect(status().isOk())
                .andExpect(jsonPath("$.linked").value(false));
        send(finance, id, Instant.now().toString(), "unclaimed").andExpect(status().isConflict());

        String first = claim(finance, id);
        JsonNode detail = getAs(boss, "/api/finance/operations/{id}", id).andExpect(status().isOk()).json();
        assertThat(detail.at("/transfer/claimedById").asLong()).isEqualTo(meId(finance));
        assertThat(detail.at("/transfer/claimedAt").asText()).isEqualTo(first);
        String due = detail.at("/transfer/dueAt").asText();
        assertThat(Instant.parse(due))
                .isEqualTo(Instant.parse(detail.at("/transaction/createdAt").asText()).plus(Duration.ofHours(72)));
        assertThat(detail.at("/transaction/status").asText()).isEqualTo("PENDING");

        postAs(finance, Map.of("txId", "missing-version", "proofKeys", List.of(PROOF_KEY)), SENT, id)
                .andExpect(status().isConflict());
        send(finance, id, first, "hash with spaces").andExpect(status().isBadRequest());
        postAs(boss, null, CLAIM, id).andExpect(status().isConflict());
        postAs(boss, Map.of("claimedAt", first), RELEASE, id).andExpect(status().isConflict());
        send(boss, id, first, "another-user").andExpect(status().isConflict());
        postAs(creator, null, CANCEL, id).andExpect(status().isConflict());
        postAs(finance, Map.of("reason", "В обработке"), REJECT, id).andExpect(status().isConflict());

        postAs(finance, Map.of("claimedAt", first), RELEASE, id).andExpect(status().isOk());
        String current = claim(finance, id);
        assertThat(current).isNotEqualTo(first);
        postAs(finance, Map.of("claimedAt", first), RELEASE, id).andExpect(status().isConflict());
        send(finance, id, first, "stale").andExpect(status().isConflict());
        send(finance, id, current, "current-claim").andExpect(status().isOk())
                .andExpect(jsonPath("$.transfer.dueAt").value(due))
                .andExpect(jsonPath("$.transaction.status").value("SENT"));
        postAs(finance, Map.of("claimedAt", current), RELEASE, id).andExpect(status().isConflict());
        postAs(boss, Map.of("reason", "Уже отправлено"), REJECT, id).andExpect(status().isConflict());
        getAs(creator, "/api/earnings/operations/{id}", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("SENT"))
                .andExpect(jsonPath("$.transfer.dueAt").value(due))
                .andExpect(jsonPath("$.transfer.txId").value("current-claim"));
        getAs(creator, "/api/earnings").andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceKopecks").value(0));
    }

    @Test
    void adminCanReviewRejectAndPayCreatorRequestsButCannotOperateOtherAccounts() {
        String admin = staff(Role.ADMIN);
        String creator = creator();
        credit(meId(creator), 20_000);
        String id = payout(creator);
        String other = payout(creator);

        assertThat(texts(getAs(admin, "/api/auth/me").json().path("tabs"), "key"))
                .contains("PAYOUTS").doesNotContain("CUSTOMER_WALLETS", "TOP_UPS", "OPERATIONS");
        getAs(admin, "/api/finance/payout-bot").andExpect(status().isOk());
        assertThat(texts(getAs(admin, "/api/finance/payouts").andExpect(status().isOk()).json(), "publicId"))
                .contains(id, other);
        getAs(admin, "/api/finance/payouts/{id}", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.transfer.transferKopecks").value(8450));
        getAs(creator, "/api/finance/payouts/{id}", id).andExpect(status().isForbidden());
        postAs(creator, Map.of("reason", "нет"), "/api/finance/payouts/{id}/reject", id).andExpect(status().isForbidden());
        postAs(admin, Map.of("filename", "receipt.pdf", "contentType", "application/pdf"),
                "/api/files/transfer-proof/presign").andExpect(status().isOk());

        String first = claim(admin, id);
        postAs(admin, Map.of("claimedAt", first), RELEASE, id).andExpect(status().isOk());
        String current = claim(admin, id);
        postAs(admin, Map.of("reason", "в работе"), "/api/finance/payouts/{id}/reject", id).andExpect(status().isConflict());
        send(admin, id, current, "admin-transfer").andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status").value("SENT"));
        postAs(admin, Map.of("reason", "слишком поздно"), "/api/finance/payouts/{id}/reject", id)
                .andExpect(status().isConflict());
        postAs(admin, Map.of("reason", "Проверьте реквизиты"), "/api/finance/payouts/{id}/reject", other)
                .andExpect(status().isOk()).andExpect(jsonPath("$.transaction.status").value("REJECTED"));
        getAs(creator, "/api/earnings").andExpect(status().isOk()).andExpect(jsonPath("$.balanceKopecks").value(10_000));

        String topUp = postAs(customer(), Map.of("amountKopecks", 100_000), "/api/wallet/top-ups")
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        getAs(admin, "/api/finance/payouts/{id}", topUp).andExpect(status().isNotFound());
        postAs(admin, Map.of("reason", "нет"), "/api/finance/payouts/{id}/reject", topUp).andExpect(status().isBadRequest());
        postAs(admin, null, CLAIM, topUp).andExpect(status().isBadRequest());
        getAs(admin, "/api/finance/customers").andExpect(status().isForbidden());
        getAs(admin, "/api/finance/operations").andExpect(status().isForbidden());
        getAs(admin, "/api/finance/operations/{id}", topUp).andExpect(status().isForbidden());
        postAs(admin, Map.of("reason", "нет"), REJECT, topUp).andExpect(status().isForbidden());
        getAs(admin, "/api/finance/top-ups").andExpect(status().isForbidden());
        postAs(admin, null, "/api/finance/top-ups/{id}/confirm", topUp).andExpect(status().isForbidden());
    }

    @Test
    void adminCannotProcessTheirOwnCreatorPayoutOrKeepAccessAfterDemotion() {
        String admin = staff(Role.ADMIN);
        long adminId = meId(admin);
        credit(adminId, 10_000);
        String own = payout(admin);
        assertThat(texts(getAs(admin, "/api/finance/payouts").andExpect(status().isOk()).json(), "publicId"))
                .doesNotContain(own);
        getAs(admin, "/api/finance/payouts/{id}", own).andExpect(status().isNotFound());
        getAs(admin, "/api/earnings/operations/{id}", own).andExpect(status().isOk());
        postAs(admin, null, CLAIM, own).andExpect(status().isForbidden());
        postAs(admin, Map.of("reason", "нет"), "/api/finance/payouts/{id}/reject", own).andExpect(status().isForbidden());
        send(admin, own, Instant.now().toString(), "self").andExpect(status().isForbidden());
        claim(staff(Role.FINANCE_MANAGER), own);

        jdbc.update("update users set role = 'CREATOR' where id = ?", adminId);
        getAs(admin, "/api/finance/payouts").andExpect(status().isForbidden());
        getAs(admin, "/api/finance/payout-bot").andExpect(status().isForbidden());
    }

    @Test
    void competingClaimsChooseExactlyOneOperatorAndReleasingAllowsCreatorToCancelOnce() throws Exception {
        String creator = creator();
        credit(meId(creator), 10_000);
        String id = payout(creator);
        String finance = staff(Role.FINANCE_MANAGER);
        String boss = superAdmin();
        race(() -> postAs(finance, null, CLAIM, id), () -> postAs(boss, null, CLAIM, id));
        JsonNode transfer = getAs(boss, "/api/finance/operations/{id}", id).json().path("transfer");
        String owner = transfer.path("claimedById").asLong() == meId(boss) ? boss : finance;
        postAs(owner, Map.of("claimedAt", transfer.path("claimedAt").asText()), RELEASE, id)
                .andExpect(status().isOk());
        postAs(creator, null, CANCEL, id).andExpect(status().isOk());
        postAs(creator, null, CANCEL, id).andExpect(status().isConflict());
        postAs(boss, null, CLAIM, id).andExpect(status().isConflict());
        getAs(creator, "/api/earnings").andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceKopecks").value(10_000))
                .andExpect(jsonPath("$.reservedKopecks").value(0));
    }

    @Test
    void concurrentDuplicateTransactionCannotSettleTwoDifferentPayouts() throws Exception {
        String creator = creator();
        credit(meId(creator), 20_000);
        String finance = staff(Role.FINANCE_MANAGER);
        String boss = superAdmin();
        String one = payout(creator);
        String two = payout(creator);
        String first = claim(finance, one);
        String second = claim(boss, two);
        String txId = "ab12".repeat(16);
        race(() -> send(finance, one, first, txId), () -> send(boss, two, second, " 0X" + txId.toUpperCase() + " "));
        JsonNode operations = getAs(creator, "/api/earnings/operations").andExpect(status().isOk()).json();
        assertThat(texts(operations, "status")).containsOnlyOnce("SENT", "PENDING");
    }

    private String payout(String creator) {
        return postAs(creator, Map.of("network", "TRC20", "walletAddress", TRON,
                        "amountKopecks", 10_000L, "expectedTransferKopecks", 8_450L), "/api/earnings/payouts")
                .andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
    }

    private String claim(String actor, String id) {
        return postAs(actor, null, CLAIM, id).andExpect(status().isOk())
                .andExpect(jsonPath("$.transfer.claimedAt").isNotEmpty()).json().at("/transfer/claimedAt").asText();
    }

    private Resp send(String actor, String id, String claimedAt, String txId) {
        return postAs(actor, Map.of("txId", txId, "proofKeys", List.of(PROOF_KEY), "claimedAt", claimedAt), SENT, id);
    }

    private void race(Supplier<Resp> left, Supplier<Resp> right) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await();
                return left.get().status();
            });
            var b = pool.submit(() -> {
                start.await();
                return right.get().status();
            });
            start.countDown();
            assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
    }
}
