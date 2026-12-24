package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.model.Role;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TopUpAddressBusinessTest extends CustomerMoneySupport {
    private static final String SETTING = "/api/superadmin/top-up-address";
    private static final String TOP_UPS = "/api/wallet/top-ups";
    private static final String FIRST = "TJRabPrwbZy45sbavfcjinPJC18kjpRTv8";
    private static final String SECOND = TRON;
    private static final Pattern CODE = Pattern.compile("<b>([0-9]{8})</b>");

    @Autowired private TransactionTemplate transactions;

    @Test
    void onlySuperAdminsCanRequestAndConfirmANonzeroTronAddressWithValidChecksum() {
        for (String token : List.of(customer(), creator(), staff(Role.ADMIN), staff(Role.FINANCE_MANAGER))) {
            getAs(token, SETTING).andExpect(status().isForbidden());
            postAs(token, Map.of("address", FIRST, "expectedVersion", 0), SETTING + "/request")
                    .andExpect(status().isForbidden());
            postAs(token, Map.of(), SETTING + "/confirm").andExpect(status().isForbidden());
        }
        String actor = staff(Role.SUPER_ADMIN);
        for (String address : List.of("TJRabPrwbZy45sbavfcjinPJC18kjpRTv9", "T9yD14Nj9j7xAB4dbGeiX9h8unkKHxuWwb")) {
            request(actor, address, 0).andExpect(status().isBadRequest());
        }
        postAs(actor, Map.of("address", FIRST), SETTING + "/request").andExpect(status().isBadRequest());
        request(actor, FIRST, 9).andExpect(status().isConflict());
        assertThat(emails.securityEmail(email(actor))).isNull();
        jdbc.update("update users set role='ADMIN' where id=?", meId(actor));
        request(actor, FIRST, 0).andExpect(status().isForbidden());
    }

    @Test
    void codeBindsActorDestinationAndVersionWithPersistentAttemptLimitAndExpiry() {
        String actor = staff(Role.SUPER_ADMIN);
        String other = staff(Role.SUPER_ADMIN);
        Approval approval = start(actor, FIRST);
        request(actor, FIRST, 0).andExpect(status().isTooManyRequests());
        confirm(other, approval, FIRST, 0, approval.code()).andExpect(status().isConflict());
        confirm(actor, approval, SECOND, 0, approval.code()).andExpect(status().isConflict());
        confirm(actor, approval, FIRST, 1, approval.code()).andExpect(status().isConflict());
        for (int i = 0; i < 5; i++) {
            confirm(actor, approval, FIRST, 0, "00000000").andExpect(status().isBadRequest());
        }
        confirm(actor, approval, FIRST, 0, approval.code()).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("""
                select attempts = 5 and code_hash is null from top_up_address_challenge where actor_id = ?
                """, Boolean.class, meId(actor))).isTrue();
        Approval expired = start(other, FIRST);
        jdbc.update("update top_up_address_challenge set expires_at=now()-interval '1 second' where actor_id=?",
                meId(other));
        confirm(other, expired, FIRST, 0, expired.code()).andExpect(status().isConflict());
        assertThat(setting(actor).required("version").asLong()).isZero();
        assertThat(setting(actor).required("history")).isEmpty();
    }

    @Test
    void concurrentChangesCommitOnceAndExistingRequestsKeepTheirOriginalDestination() throws Exception {
        String first = staff(Role.SUPER_ADMIN);
        String second = staff(Role.SUPER_ADMIN);
        long firstId = meId(first);
        long secondId = meId(second);
        String customer = customer();
        JsonNode initial = setting(first);
        assertThat(initial.required("version").asLong()).isZero();
        String old = initial.required("address").asText();
        assertThat(wallet(customer).required("topUpTronAddress").asText()).isEqualTo(old);
        var existing = postAs(customer, Map.of("amountKopecks", 10_000L), TOP_UPS)
                .andExpect(status().isCreated()).json();
        String id = existing.required("transaction").required("publicId").asText();
        Approval one = start(first, FIRST);
        Approval two = start(second, SECOND);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> race(barrier, first, one, FIRST));
            var b = pool.submit(() -> race(barrier, second, two, SECOND));
            int left = a.get(30, TimeUnit.SECONDS);
            int right = b.get(30, TimeUnit.SECONDS);
            assertThat(List.of(left, right)).containsExactlyInAnyOrder(200, 409);
            String next = left == 200 ? FIRST : SECOND;
            Approval accepted = left == 200 ? one : two;
            String winner = left == 200 ? first : second;
            confirm(winner, accepted, next, 0, accepted.code()).andExpect(status().isConflict());
            JsonNode changed = setting(first);
            assertThat(changed.required("version").asLong()).isOne();
            assertThat(changed.required("address").asText()).isEqualTo(next);
            assertThat(changed.required("history")).hasSize(1);
            var change = changed.required("history").required(0);
            assertThat(change.required("previousAddress").asText()).isEqualTo(old);
            assertThat(change.required("address").asText()).isEqualTo(next);
            assertThat(change.required("changedByName").asText()).isEqualTo("Сотрудник");
            assertThat(Instant.parse(change.required("changedAt").asText()))
                    .isEqualTo(Instant.parse(changed.required("updatedAt").asText()));
            assertThat(changed.toString()).doesNotContain("codeHash", "challengeId", "actorId", "email");
            request(winner, next, 1).andExpect(status().isBadRequest());

            assertThat(wallet(customer).required("topUpTronAddress").asText()).isEqualTo(next);
            postAs(customer, Map.of("amountKopecks", 10_000L, "expectedTronAddress", old), TOP_UPS)
                    .andExpect(status().isConflict());
            assertThat(operations(customer)).hasSize(1);
            JsonNode created = postAs(customer, Map.of("amountKopecks", 10_000L, "expectedTronAddress", next), TOP_UPS)
                    .andExpect(status().isCreated()).json();
            assertThat(created.at("/transfer/tronAddress").asText()).isEqualTo(next);
            var previous = getAs(customer, "/api/wallet/operations/{id}", id).andExpect(status().isOk()).json();
            assertThat(previous.at("/transfer/tronAddress").asText()).isEqualTo(old);
            assertThat(balance(customer)).isZero();
        } finally {
            pool.shutdownNow();
            // База тестов общая. Возвращаем только собственную синтетическую смену.
            transactions.executeWithoutResult(tx -> {
                if (jdbc.update("delete from top_up_address_history where version=1 and actor_id in (?, ?)",
                        firstId, secondId) == 1) {
                    jdbc.update("update top_up_address set address=null, version=0, updated_at=null where version=1");
                }
            });
        }
    }

    private int race(CyclicBarrier barrier, String actor, Approval approval, String address) throws Exception {
        barrier.await(10, TimeUnit.SECONDS);
        return confirm(actor, approval, address, 0, approval.code()).status();
    }

    private record Approval(String id, String code) {}

    private Approval start(String actor, String address) {
        String email = email(actor);
        String login = emails.lastCode(email);
        JsonNode challenge = request(actor, address, 0).andExpect(status().isOk()).json();
        assertThat(challenge).hasSize(2);
        assertThat(Instant.parse(challenge.required("expiresAt").asText())).isAfter(Instant.now());
        String body = emails.securityEmail(email);
        assertThat(body).contains(address, setting(actor).required("address").asText());
        var code = CODE.matcher(body);
        assertThat(code.find()).isTrue();
        assertThat(emails.lastCode(email)).isEqualTo(login);
        return new Approval(challenge.required("challengeId").asText(), code.group(1));
    }

    private String email(String actor) {
        return getAs(actor, "/api/auth/me").andExpect(status().isOk()).json().required("email").asText();
    }

    private JsonNode setting(String actor) {
        return getAs(actor, SETTING).andExpect(status().isOk()).json();
    }

    private Resp request(String actor, String address, long version) {
        return postAs(actor, Map.of("address", address, "expectedVersion", version), SETTING + "/request");
    }

    private Resp confirm(String actor, Approval approval, String address, long version, String code) {
        return postAs(actor, Map.of("address", address, "expectedVersion", version,
                "challengeId", approval.id(), "code", code), SETTING + "/confirm");
    }
}
