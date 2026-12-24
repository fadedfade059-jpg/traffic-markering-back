package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.model.Role;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Срез выплат на временной PostgreSQL. Все суммы и заявки синтетические, переводы не выполняются. */
@TestPropertySource(properties = {"earnings.enabled=false", "earnings.approval-cron=0 0 0 * * *",
        "earnings.approval-hold-days=4", "earnings.min-payout-usd=17"})
class PayoutDashboardBusinessTest extends CreatorFlowSupport {
    private static final String API = "/api/superadmin/dashboard/payouts";
    private static final String DAY = API + "?days=1";
    @Autowired private PlatformTransactionManager transactions;

    @Test
    void onlyCurrentSuperAdminsCanReadAndDaysAreValidated() {
        getAs(null, API).andExpect(status().isUnauthorized());
        for (String token : new String[]{creator(), customer(), staff(Role.ADMIN), staff(Role.FINANCE_MANAGER)}) {
            getAs(token, API).andExpect(status().isForbidden());
        }
        Actor staff = newStaff(Role.SUPER_ADMIN);
        getAs(staff.token(), API).andExpect(status().isOk());
        jdbc.update("update users set role='ADMIN' where id=?", staff.id());
        getAs(staff.token(), API).andExpect(status().isForbidden());

        String boss = superAdmin();
        getAs(boss, API + "?days=0").andExpect(status().isBadRequest());
        getAs(boss, API + "?days=366").andExpect(status().isBadRequest());
        JsonNode all = readDashboard(boss, API);
        assertThat(all.required("from").isNull()).isTrue();
        assertThat(all.required("holdDays").asInt()).isEqualTo(4);
        assertThat(all.required("minimumKopecks").asLong()).isEqualTo(1_700);
        assertThat(all.required("nextCreditAt").isNull()).isTrue();
        JsonNode year = readDashboard(boss, API + "?days=365");
        assertThat(Duration.between(instant(year, "from"), instant(year, "asOf"))).isEqualTo(Duration.ofDays(365));
    }

    @Test
    void openAmountsIgnorePeriodButSubmittedGroupsUseRequestDateAndDeductBothFees() {
        String boss = superAdmin();
        long manager = newStaff(Role.FINANCE_MANAGER).id();
        withFixtures(() -> {
            long wallet = wallet(Role.CREATOR, 0, "NEW");
            JsonNode before = readDashboard(boss, DAY);
            JsonNode beforeAll = readDashboard(boss, API);
            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            Instant recent = now.minus(Duration.ofHours(2));
            Instant old = Instant.parse("2002-02-02T22:45:00Z");
            Instant approval = Instant.parse("2000-09-10T18:00:00Z");
            Instant firstCreated = Instant.parse("2001-01-01T22:45:00Z");
            String fallback = payout(wallet, "PENDING", old, null, 5_100, 500, 100);
            String first = payout(wallet, "PENDING", firstCreated, approval, 10_100, 1_000, 100);
            jdbc.update("""
                    update transfer set claimed_by=?, claimed_at=now()
                    where transaction_id=(select id from wallet_transaction where public_id=?)
                    """, manager, first);
            payout(wallet, "PENDING", now.minus(Duration.ofHours(60)), null, 3_300, 330, 70);
            payout(wallet, "PENDING", recent, now.minus(Duration.ofDays(10)), 4_000, 400, 0);
            String sent = payout(wallet, "SENT", recent, null, 6_000, 500, 100);
            String legacy = payout(wallet, "SENT", old, approval, 7_000, 600, 100);
            // Имитируем отправленный до миграции перевод без метки нового окна.
            jdbc.update("""
                    update transfer set payout_window_hours=null
                    where transaction_id=(select id from wallet_transaction where public_id=?)
                    """, legacy);
            JsonNode history = getAs(boss, "/api/finance/operations/{id}", legacy)
                    .andExpect(status().isOk()).json().required("transfer");
            assertThat(instant(history, "approvedAt")).isEqualTo(approval);
            assertThat(instant(history, "dueAt")).isEqualTo(approval.plus(Duration.ofHours(168)));
            payout(wallet, "CONFIRMED", old, null, 12_000, 1_100, 100);
            payout(wallet, "CONFIRMED", recent, null, 8_000, 700, 100);
            payout(wallet, "REJECTED", recent, null, 9_000, 800, 100);
            payout(wallet, "CANCELLED", recent, null, 10_000, 900, 100);
            payout(wallet, "EXPIRED", recent, null, 11_000, 1_000, 100);
            payout(wallet, "PENDING", now.plus(Duration.ofDays(1)), null, 13_000, 1_200, 100);

            // Два чека одной заявки, тренировочная заявка и вывод заказчика не увеличивают итог.
            jdbc.update("""
                    insert into transfer_proof(transfer_id, position, file_key)
                    select t.id, p.idx, 'test-receipt-' || p.idx from transfer t
                    join wallet_transaction w on w.id=t.transaction_id cross join generate_series(0,1) as p(idx)
                    where w.public_id=?
                    """, sent);
            jdbc.update("""
                    insert into payout_trial(public_id, tester_id, network, amount, commission, fee)
                    values (?, ?, 'TRC20', 90000, 8000, 100)
                    """, publicId(), manager);
            String other = payout(wallet(Role.CUSTOMER, 0, null), "PENDING", recent, null, 80_000, 0, 0);
            jdbc.update("update wallet_transaction set type='WITHDRAWAL' where public_id=?", other);

            JsonNode day = readDashboard(boss, DAY);
            totals(before, day, "pending", 4, 22_500, 20_000);
            totals(before, day, "overdue", 2, 15_200, 13_500);
            totals(before, day, "dueWithinDay", 1, 3_300, 2_900);
            totals(before, day, "sent", 2, 13_000, 11_700);
            totals(before, day, "submitted", 6, 48_000, 43_200);
            totals(before, day, "submittedPending", 1, 4_000, 3_600);
            totals(before, day, "submittedSent", 1, 6_000, 5_400);
            totals(before, day, "submittedConfirmed", 1, 8_000, 7_200);
            totals(before, day, "submittedCancelled", 1, 10_000, 9_000);
            totals(before, day, "submittedRejected", 1, 9_000, 8_100);
            totals(before, day, "submittedOther", 1, 11_000, 9_900);
            assertThat(day.required("submittedConfirmed").required("referralKopecks").isNull()).isTrue();
            JsonNode all = readDashboard(boss, API);
            totals(beforeAll, all, "submitted", 11, 85_500, 76_700);
            for (String group : List.of("pending", "overdue", "dueWithinDay", "sent", "urgent", "deadlines")) {
                assertThat(day.required(group)).as(group).isEqualTo(all.required(group));
            }

            JsonNode urgent = day.required("urgent");
            JsonNode claimed = urgent.required(0);
            assertThat(claimed.required("publicId").asText()).isEqualTo(first);
            assertThat(claimed.required("claimed").asBoolean()).isTrue();
            assertThat(claimed.required("overdue").asBoolean()).isTrue();
            assertThat(instant(claimed, "createdAt")).isEqualTo(firstCreated);
            assertThat(instant(claimed, "approvedAt")).isEqualTo(approval);
            assertThat(instant(claimed, "dueAt")).isEqualTo(firstCreated.plus(Duration.ofHours(72)));
            assertThat(claimed.required("grossKopecks").asLong()).isEqualTo(10_100);
            assertThat(claimed.required("netKopecks").asLong()).isEqualTo(9_000);
            JsonNode unclaimed = urgent.required(1);
            assertThat(unclaimed.required("publicId").asText()).isEqualTo(fallback);
            assertThat(unclaimed.required("approvedAt").isNull()).isTrue();
            assertThat(unclaimed.required("claimed").asBoolean()).isFalse();
            assertThat(instant(unclaimed, "dueAt")).isEqualTo(old.plus(Duration.ofHours(72)));
            assertThat(urgent.findValuesAsText("publicId")).doesNotContain(sent, other);
            // 22:45 UTC уже относятся к следующему календарному дню в Москве.
            JsonNode earliest = day.required("deadlines").required(0);
            assertThat(earliest.required("date").asText()).isEqualTo("2001-01-05");
            assertThat(earliest.at("/pending/count").asLong()).isEqualTo(1);
            assertThat(earliest.at("/pending/netKopecks").asLong()).isEqualTo(9_000);
            assertThat(day.toString()).doesNotContain("userId", "walletId", "claimedBy", "telegramId",
                    "tronAddress", "walletAddress", "txId", "test-receipt-", "test-address", "test-comment");
        });
    }

    @Test
    void rewardsUseCreditTimeWhileFundingUsesGrossAmountsAndSubmissionTime() {
        String boss = superAdmin();
        withFixtures(() -> {
            long wallet = wallet(Role.CREATOR, 0, "NEW");
            Instant old = Instant.parse("2003-01-01T10:00:00Z");
            Instant recent = Instant.now().minus(Duration.ofHours(3));
            JsonNode before = readDashboard(boss, DAY);
            JsonNode beforeAll = readDashboard(boss, API);
            long previous = source(wallet, "REFERRAL_REWARD", "DONE", old, 4_077);
            long current = source(wallet, "REFERRAL_REWARD", "DONE", recent, 3_900);
            source(wallet, "REFERRAL_REWARD", "PENDING", recent, 5_000);
            source(wallet, "REFERRAL_REWARD", "DONE", recent.plus(Duration.ofDays(1)), 6_000);
            source(wallet(Role.CUSTOMER, 0, null), "REFERRAL_REWARD", "DONE", recent, 7_000);

            // Два источника не удваивают заявку. Из каждого вознаграждения списана только его часть.
            String pending = payout(wallet, "PENDING", old.plusSeconds(60), null, 4_000, 400, 300);
            fund(pending, previous, 1_077);
            fund(pending, source(wallet, "EARNING", "DONE", old, 2_923), 2_923);
            String sent = payout(wallet, "SENT", recent.plusSeconds(60), null, 4_000, 400, 300);
            fund(sent, current, 900);
            fund(sent, source(wallet, "ADMIN_CREDIT", "DONE", recent, 3_100), 3_100);
            fund(payout(wallet, "CONFIRMED", old.plusSeconds(120), null, 3_000, 300, 300), previous, 3_000);
            fund(payout(wallet, "CONFIRMED", recent.plusSeconds(120), null, 3_000, 300, 300), current, 3_000);

            JsonNode day = readDashboard(boss, DAY);
            JsonNode all = readDashboard(boss, API);
            assertThat(delta(before, day, "referralEarnedKopecks")).isEqualTo(3_900);
            assertThat(delta(beforeAll, all, "referralEarnedKopecks")).isEqualTo(7_977);
            totals(before, day, "pending", 1, 4_000, 3_300);
            totals(before, day, "sent", 1, 4_000, 3_300);
            totals(before, day, "submittedConfirmed", 1, 3_000, 2_400);
            referralDelta(before, day, "pending", 1_077);
            referralDelta(before, day, "sent", 900);
            referralDelta(before, day, "submittedPending", 0);
            referralDelta(before, day, "submittedConfirmed", 3_000);
            referralDelta(beforeAll, all, "submittedConfirmed", 6_000);
            assertThat(day.required("pending")).isEqualTo(all.required("pending"));
            assertThat(day.required("sent")).isEqualTo(all.required("sent"));
        });
    }

    @Test
    void incompleteOrForeignFundingMakesOnlyAffectedTotalsUnknown() {
        String boss = superAdmin();
        withFixtures(() -> {
            long wallet = wallet(Role.CREATOR, 0, "NEW");
            long other = wallet(Role.CREATOR, 0, "NEW");
            Instant creditAt = Instant.now().minus(Duration.ofHours(2));
            Instant created = creditAt.plusSeconds(60);
            JsonNode before = readDashboard(boss, DAY);
            fund(payout(wallet, "PENDING", created, null, 2_000, 200, 300),
                    source(wallet, "REFERRAL_REWARD", "DONE", creditAt, 2_000), 2_000);
            // Не хватает одного цента. Нельзя показывать ни неполный итог, ни ноль.
            fund(payout(wallet, "PENDING", created, null, 2_000, 200, 300),
                    source(wallet, "EARNING", "DONE", creditAt, 2_000), 1_999);
            fund(payout(wallet, "SENT", created, null, 2_000, 200, 300),
                    source(other, "REFERRAL_REWARD", "DONE", creditAt, 2_000), 2_000);
            fund(payout(wallet, "CONFIRMED", created, null, 2_000, 200, 300),
                    source(wallet, "EARNING", "DONE", creditAt, 2_000), 2_000);
            JsonNode day = readDashboard(boss, DAY);
            totals(before, day, "pending", 2, 4_000, 3_000);
            totals(before, day, "sent", 1, 2_000, 1_500);
            for (String bucket : List.of("pending", "sent", "submitted", "submittedPending", "submittedSent")) {
                assertThat(day.required(bucket).required("referralKopecks").isNull()).as(bucket).isTrue();
            }
            referralDelta(before, day, "submittedConfirmed", 0);

            fund(payout(wallet, "CONFIRMED", created, null, 2_000, 200, 300),
                    source(wallet, "REFERRAL_REWARD", "DONE", creditAt, 1_999), 2_000);
            JsonNode invalid = readDashboard(boss, DAY);
            assertThat(invalid.required("submittedConfirmed").required("referralKopecks").isNull()).isTrue();
        });
    }

    @Test
    void urgentListIsBoundedAndOrderedEvenThoughTotalsAndCalendarIncludeEveryRequest() {
        String boss = superAdmin();
        withFixtures(() -> {
            long wallet = wallet(Role.CREATOR, 0, "NEW");
            Instant start = Instant.parse("2000-03-10T10:00:00Z");
            JsonNode before = readDashboard(boss, DAY);
            List<String> expected = new ArrayList<>();
            for (int i = 15; i >= 0; i--) {
                expected.add(0, payout(wallet, "PENDING", start.plusSeconds(i), null, 2_000, 100, 50));
            }
            JsonNode result = readDashboard(boss, DAY);
            totals(before, result, "pending", 16, 32_000, 29_600);
            totals(before, result, "submitted", 0, 0, 0);
            assertThat(result.required("urgent").findValuesAsText("publicId"))
                    .containsExactlyElementsOf(expected.subList(0, 15));
            JsonNode bucket = result.required("deadlines").required(0);
            assertThat(bucket.required("date").asText()).isEqualTo("2000-03-13");
            assertThat(bucket.at("/pending/count").asLong()).isEqualTo(16);
            assertThat(bucket.at("/pending/netKopecks").asLong()).isEqualTo(29_600);
        });
    }

    @Test
    void creatorFundsRespectMinimumAndBlockWhileChatCountsRespectRoleAndCurrentUser() {
        Actor boss = newStaff(Role.SUPER_ADMIN);
        Actor manager = newStaff(Role.FINANCE_MANAGER);
        Actor creator = newCreator();
        withFixtures(() -> {
            JsonNode before = readDashboard(boss.token(), DAY);
            assertThat(before.required("chatLinked").asBoolean()).isFalse();
            wallet(Role.CUSTOMER, 55_000, null);
            wallet(Role.ADMIN, 60_000, null);
            wallet(Role.CREATOR, 0, "NEW");
            wallet(Role.CREATOR, 1_699, "TRUSTED");
            wallet(Role.CREATOR, 1_700, "NEW");
            wallet(Role.CREATOR, 2_001, "RESTRICTED");
            wallet(Role.CREATOR, 4_000, "BLOCKED");
            for (Actor actor : List.of(manager, creator)) {
                bind(actor);
            }
            JsonNode others = readDashboard(boss.token(), DAY);
            assertThat(delta(before, others, "linkedChats")).isEqualTo(1);
            assertThat(others.required("chatLinked").asBoolean()).isFalse();
            bind(boss);
            JsonNode after = readDashboard(boss.token(), DAY);
            assertThat(delta(before, after, "linkedChats")).isEqualTo(2);
            assertThat(after.required("chatLinked").asBoolean()).isTrue();
            assertThat(delta(before, after, "walletKopecks")).isEqualTo(9_400);
            assertThat(delta(before, after, "eligibleWallets")).isEqualTo(2);
            assertThat(delta(before, after, "eligibleKopecks")).isEqualTo(3_701);
            assertThat(delta(before, after, "blockedWalletKopecks")).isEqualTo(4_000);
        });
    }

    private void bind(Actor actor) {
        jdbc.update("insert into payout_chat_binding(user_id, telegram_id) values (?,?)",
                actor.id(), 40_000_000_000L + actor.id());
    }

    private long wallet(Role role, long amount, String trust) {
        Long user = jdbc.queryForObject("""
                insert into users(username, name, role, verified_at)
                values (?, 'Тест сводки', ?, now()) returning id
                """, Long.class, uniqueEmail("payout-dashboard"), role.name());
        if (trust != null) {
            jdbc.update("insert into creator_profile(id, user_id, trust_level) values (?,?,?)",
                    UUID.randomUUID(), user, trust);
        }
        return jdbc.queryForObject("insert into wallet(user_id, balance_kopecks) values (?,?) returning id",
                Long.class, user, amount);
    }

    private String payout(long wallet, String state, Instant created, Instant approved, long gross, long fee, long network) {
        String id = publicId();
        Long transaction = jdbc.queryForObject("""
                insert into wallet_transaction(public_id, wallet_id, type, status, amount_kopecks,
                    balance_after_kopecks, created_at, comment)
                values (?, ?, 'PAYOUT', ?, ?, 0, ?, 'test-comment') returning id
                """, Long.class, id, wallet, state, -gross, Timestamp.from(created));
        jdbc.update("""
                insert into transfer(transaction_id, tron_address, commission_kopecks, network_fee_kopecks,
                    created_at, payout_approved_at, payout_window_hours) values (?, 'test-address', ?, ?, ?, ?, ?)
                """, transaction, fee, network, Timestamp.from(created), approved == null ? null : Timestamp.from(approved),
                "PENDING".equals(state) ? 72 : null);
        return id;
    }

    private static String publicId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private long source(long wallet, String type, String state, Instant at, long amount) {
        return jdbc.queryForObject("""
                insert into wallet_transaction(public_id, wallet_id, type, status, amount_kopecks,
                    balance_after_kopecks, created_at) values (?, ?, ?, ?, ?, ?, ?) returning id
                """, Long.class, publicId(), wallet, type, state, amount, amount, Timestamp.from(at));
    }

    private void fund(String payout, long credit, long amount) {
        jdbc.update("""
                insert into payout_funding(payout_id, credit_id, amount_kopecks)
                select id, ?, ? from wallet_transaction where public_id=?
                """, credit, amount, payout);
    }

    private JsonNode readDashboard(String token, String url) {
        return getAs(token, url).andExpect(status().isOk()).json();
    }

    private static Instant instant(JsonNode node, String key) {
        return Instant.parse(node.required(key).asText());
    }

    private static long delta(JsonNode before, JsonNode after, String field) {
        return after.required(field).longValue() - before.required(field).longValue();
    }

    private static void referralDelta(JsonNode before, JsonNode after, String bucket, long expected) {
        JsonNode start = before.required(bucket).required("referralKopecks");
        JsonNode end = after.required(bucket).required("referralKopecks");
        assertThat(start.isIntegralNumber() && end.isIntegralNumber()).as(bucket).isTrue();
        assertThat(end.longValue() - start.longValue()).as(bucket).isEqualTo(expected);
    }

    private static void totals(JsonNode before, JsonNode after, String field, long count, long gross, long net) {
        JsonNode start = before.required(field);
        JsonNode end = after.required(field);
        assertThat(delta(start, end, "count")).as("%s count", field).isEqualTo(count);
        assertThat(delta(start, end, "grossKopecks")).as("%s gross", field).isEqualTo(gross);
        assertThat(delta(start, end, "netKopecks")).as("%s net", field).isEqualTo(net);
    }

    // Встроенную БД делят бизнес-тесты. Не оставляем в ней просроченных заявок и фиктивных привязок.
    private void withFixtures(Runnable action) {
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            action.run();
        });
    }
}
