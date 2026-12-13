package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Супер-админ: дашборд платформы, пользователи и роли, ручное зачисление, передача объявления, рассылки, модераторы */
class SuperAdminBusinessTest extends CustomerMoneySupport {

    @Test
    void dashboardCountsConfirmedTopUpsAndCommission() {
        String boss = superAdmin();
        JsonNode before = getAs(boss, "/api/superadmin/dashboard?days=7").andExpect(status().isOk()).json();
        long seriesBefore = seriesSum(boss, "topUpsKopecks");

        String customer = customer();
        String finance = staff(Role.FINANCE_MANAGER);
        String topUp = postAs(customer, Map.of("amountKopecks", 200_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", topUp).andExpect(status().isOk());
        // Ручное зачисление с номером транзакции — тоже пришедшие деньги, но без комиссии
        credit(meId(customer), 50_000L);

        JsonNode after = getAs(boss, "/api/superadmin/dashboard?days=7").andExpect(status().isOk()).json();
        assertThat(after.get("periodDays").asInt()).isEqualTo(7);
        assertThat(after.get("commissionPercent").decimalValue()).isEqualByComparingTo("10");
        assertThat(after.at("/topUpsKopecks/total").asLong() - before.at("/topUpsKopecks/total").asLong())
                .isEqualTo(250_000L);
        assertThat(after.at("/topUpsKopecks/period").asLong() - before.at("/topUpsKopecks/period").asLong())
                .isEqualTo(250_000L);
        assertThat(after.at("/commissionKopecks/period").asLong() - before.at("/commissionKopecks/period").asLong())
                .isEqualTo(20_000L);
        assertThat(after.at("/customers/period").asLong() - before.at("/customers/period").asLong()).isEqualTo(1L);
        assertThat(seriesSum(boss, "topUpsKopecks") - seriesBefore).isEqualTo(250_000L);

        // По умолчанию — 30 дней
        getAs(boss, "/api/superadmin/dashboard").andExpect(status().isOk()).andExpect(jsonPath("$.periodDays").value(30));
    }

    @Test
    void dashboardRejectsBadPeriodStepAndZone() {
        String boss = superAdmin();
        getAs(boss, "/api/superadmin/dashboard?days=0").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Период — от 1 до 365 дней"));
        getAs(boss, "/api/superadmin/dashboard?days=366").andExpect(status().isBadRequest());
        getAs(boss, "/api/superadmin/dashboard/series?step=YEAR").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Некорректный параметр step: YEAR"));
        getAs(boss, "/api/superadmin/dashboard/series?step=DAY&tz=Mars/Base").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Неизвестный часовой пояс: Mars/Base"));

        JsonNode weekly = getAs(boss, "/api/superadmin/dashboard/series?step=WEEK&days=28&tz=Europe/Moscow")
                .andExpect(status().isOk())
                .json();
        assertThat(weekly.get("step").asText()).isEqualTo("WEEK");
        assertThat(weekly.get("timeZone").asText()).isEqualTo("Europe/Moscow");
        assertThat(weekly.get("points").size()).isBetween(4, 6);
        // Без периода — с первой активности на платформе
        getAs(boss, "/api/superadmin/dashboard/series?step=MONTH")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timeZone").value("Z"));
    }

    @Test
    void superAdminGrantsServiceRoleAndTheEmployeeLogsIn() {
        String boss = superAdmin();
        String email = uniqueEmail("Finance.Manager").toUpperCase();

        JsonNode granted = postAs(boss, Map.of("email", email, "role", "FINANCE_MANAGER"), "/api/superadmin/users")
                .andExpect(status().isOk())
                .json();
        String normalized = email.toLowerCase();
        assertThat(granted.get("email").asText()).isEqualTo(normalized);
        assertThat(granted.get("role").asText()).isEqualTo("FINANCE_MANAGER");
        assertThat(granted.get("name").asText()).isEqualTo(normalized.substring(0, normalized.indexOf('@')));

        String finance = login(normalized);
        getAs(finance, "/api/finance/customers").andExpect(status().isOk());
        getAs(finance, "/api/superadmin/users").andExpect(status().isForbidden());

        // Заказчика можно переназначить, имя меняется, если передано
        String customerEmail = uniqueEmail("convert");
        register(customerEmail, "Был заказчиком", Role.CUSTOMER, null);
        postAs(boss, Map.of("email", customerEmail, "name", " Стал креатором ", "role", "CREATOR"), "/api/superadmin/users")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("CREATOR"))
                .andExpect(jsonPath("$.name").value("Стал креатором"));

        JsonNode users = getAs(boss, "/api/superadmin/users").andExpect(status().isOk()).json();
        assertThat(find(users, "email", normalized).get("role").asText()).isEqualTo("FINANCE_MANAGER");
        assertThat(find(users, "email", customerEmail).get("roleDescription").asText()).isEqualTo("Креатор");
    }

    @Test
    void superAdminRoleCannotBeGrantedOrTaken() {
        String boss = superAdmin();
        postAs(boss, Map.of("email", uniqueEmail("x"), "role", "SUPER_ADMIN"), "/api/superadmin/users")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Назначить можно только роль")));
        postAs(boss, Map.of("email", SUPER_ADMIN_EMAIL, "role", "ADMIN"), "/api/superadmin/users")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("SUPER_ADMIN_EMAIL")));
        postAs(boss, Map.of("email", uniqueEmail("x"), "role", "WIZARD"), "/api/superadmin/users")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("роль должна быть одной из")));
        postAs(boss, Map.of("email", "not-an-email", "role", "ADMIN"), "/api/superadmin/users")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Некорректный e-mail"));
    }

    @Test
    void manualCreditNeedsTransactionAndGoesToCustomersAndCreatorsOnly() {
        String boss = superAdmin();
        String customer = customer();
        long customerId = meId(customer);
        String txId = "manual-" + UUID.randomUUID();

        Map<String, Object> body = new HashMap<>();
        body.put("amountKopecks", 12_345L);
        body.put("txId", "  " + txId + "  ");
        body.put("proofKeys", List.of(PROOF_KEY));
        body.put("comment", "  оплата по счёту  ");
        JsonNode credited = postAs(boss, body, "/api/superadmin/users/{id}/wallet-credit", customerId)
                .andExpect(status().isCreated())
                .json();
        assertThat(credited.at("/transaction/type").asText()).isEqualTo("ADMIN_CREDIT");
        assertThat(credited.at("/transaction/status").asText()).isEqualTo("DONE");
        assertThat(credited.at("/transaction/comment").asText()).isEqualTo("оплата по счёту");
        assertThat(credited.at("/transaction/source/kind").asText()).isEqualTo("ADMIN");
        assertThat(credited.at("/transaction/destination/kind").asText()).isEqualTo("CUSTOMER_WALLET");
        // Перевод сохранён рядом с проводкой: номер транзакции, скриншот, без комиссии
        assertThat(credited.at("/transfer/txId").asText()).isEqualTo(txId);
        assertThat(credited.at("/transfer/commissionKopecks").asLong()).isZero();
        assertThat(credited.at("/transfer/transferKopecks").asLong()).isEqualTo(12_345L);
        assertThat(credited.at("/transfer/proofs/0/key").asText()).isEqualTo(PROOF_KEY);
        assertThat(credited.at("/transfer/confirmedAt").asText()).isNotEmpty();
        assertThat(balance(customer)).isEqualTo(12_345L);

        // Скриншоты необязательны, пустой комментарий — по умолчанию
        postAs(boss, Map.of("amountKopecks", 1L, "txId", "manual-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", customerId)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.transaction.comment").value("Зачислено администратором"));
        assertThat(balance(customer)).isEqualTo(12_346L);

        // Тот же перевод второй раз не зачислить, даже другому пользователю и в другом регистре
        postAs(boss, Map.of("amountKopecks", 100L, "txId", txId.toUpperCase()),
                "/api/superadmin/users/{id}/wallet-credit", meId(customer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("уже зачислена")));
        // Без номера транзакции и с чужим ключом файла — нельзя
        postAs(boss, Map.of("amountKopecks", 100L), "/api/superadmin/users/{id}/wallet-credit", customerId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Укажите номер транзакции перевода"));
        postAs(boss, Map.of("amountKopecks", 100L, "txId", "manual-" + UUID.randomUUID(),
                        "proofKeys", List.of("campaign-photos/x.png")),
                "/api/superadmin/users/{id}/wallet-credit", customerId)
                .andExpect(status().isBadRequest());
        postAs(boss, Map.of("amountKopecks", 0, "txId", "manual-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", customerId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Сумма должна быть больше нуля"));
        String financeEmail = uniqueEmail("no-wallet");
        jdbc.update("insert into users (username, name, role, created_at) values (?, 'Финансист', 'FINANCE_MANAGER', now())",
                financeEmail);
        Long financeId = jdbc.queryForObject("select id from users where username = ?", Long.class, financeEmail);
        postAs(boss, Map.of("amountKopecks", 100L, "txId", "manual-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", financeId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Кошелёк есть только у заказчиков и креаторов")));
        postAs(boss, Map.of("amountKopecks", 100L, "txId", "manual-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", Long.MAX_VALUE)
                .andExpect(status().isNotFound());

        // Не супер-админу ручное зачисление закрыто
        postAs(staff(Role.ADMIN), Map.of("amountKopecks", 100L, "txId", "manual-" + UUID.randomUUID()),
                "/api/superadmin/users/{id}/wallet-credit", customerId)
                .andExpect(status().isForbidden());
        assertThat(balance(customer)).isEqualTo(12_346L);
    }

    @Test
    void topUpWithManuallyCreditedTransactionIsNotConfirmedTwice() {
        String customer = customer();
        String finance = staff(Role.FINANCE_MANAGER);
        String txId = "both-" + UUID.randomUUID();
        String topUp = postAs(customer, Map.of("amountKopecks", 50_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        postAs(customer, Map.of("txId", txId, "proofKeys", List.of(PROOF_KEY)), "/api/wallet/top-ups/{id}/paid", topUp)
                .andExpect(status().isOk());

        // Супер-админ не зачислит перевод, по которому уже есть заявка на пополнение
        postAs(superAdmin(), Map.of("amountKopecks", 50_000L, "txId", txId),
                "/api/superadmin/users/{id}/wallet-credit", meId(customer))
                .andExpect(status().isConflict());

        // И наоборот: перевод, уже зачисленный вручную, финансист по заявке не подтвердит
        String other = customer();
        String otherTxId = "both-" + UUID.randomUUID();
        postAs(superAdmin(), Map.of("amountKopecks", 50_000L, "txId", otherTxId),
                "/api/superadmin/users/{id}/wallet-credit", meId(other))
                .andExpect(status().isCreated());
        String otherTopUp = postAs(other, Map.of("amountKopecks", 50_000L), "/api/wallet/top-ups")
                .andExpect(status().isCreated())
                .json().at("/transaction/publicId").asText();
        postAs(other, Map.of("txId", otherTxId, "proofKeys", List.of(PROOF_KEY)), "/api/wallet/top-ups/{id}/paid", otherTopUp)
                .andExpect(status().isOk());
        postAs(finance, null, "/api/finance/top-ups/{id}/confirm", otherTopUp)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("уже зачислена вручную")));
        assertThat(balance(other)).isEqualTo(50_000L);
    }

    @Test
    void sameTransactionSentInParallelIsCreditedOnce() throws Exception {
        String boss = superAdmin();
        String first = customer();
        String second = customer();
        String txId = "race-" + UUID.randomUUID();
        // Двойной клик (тот же кошелёк) и два админа на разные кошельки — все запросы стартуют одновременно
        List<Long> recipients = List.of(meId(first), meId(first), meId(second), meId(second));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(recipients.size());
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Future<Integer>> requests = new ArrayList<>();
            for (Long recipient : recipients) {
                requests.add(pool.submit(() -> {
                    start.await();
                    return postAs(boss, Map.of("amountKopecks", 10_000L, "txId", txId),
                            "/api/superadmin/users/{id}/wallet-credit", recipient).status();
                }));
            }
            start.countDown();
            for (Future<Integer> request : requests) {
                statuses.add(request.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409);
        assertThat(balance(first) + balance(second)).isEqualTo(10_000L);
    }

    @Test
    void campaignIsHandedOverToAnotherCustomer() {
        String boss = superAdmin();
        String owner = fundedCustomer(2 * MIN_BUDGET);
        String recipient = customer();
        long recipientId = meId(recipient);
        long ownerId = meId(owner);

        String id = activeCampaign(owner, "Передаю бренду", MIN_BUDGET).get("id").asText();
        String second = activeCampaign(owner, "Передаю без бюджета", MIN_BUDGET).get("id").asText();
        String draft = postAs(owner, null, "/api/campaigns/drafts").andExpect(status().isOk()).json().get("id").asText();
        assertThat(balance(owner)).isZero();

        // У получателя нет денег на бюджет — откатывается всё: объявление и резерв остаются у владельца
        postAs(boss, Map.of("userId", recipientId, "budgetKopecks", MIN_BUDGET),
                "/api/superadmin/campaigns/{id}/transfer", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("Свободных средств не хватает")));
        getAs(owner, "/api/campaigns/{id}", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.budgetKopecks").value(MIN_BUDGET));
        assertThat(balance(owner)).isZero();

        postAs(boss, Map.of("userId", ownerId), "/api/superadmin/campaigns/{id}/transfer", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Объявление уже принадлежит этому заказчику"));
        postAs(boss, Map.of("userId", meId(creator())), "/api/superadmin/campaigns/{id}/transfer", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Передать объявление можно только заказчику")));
        postAs(boss, Map.of("userId", Long.MAX_VALUE), "/api/superadmin/campaigns/{id}/transfer", id)
                .andExpect(status().isNotFound());
        postAs(boss, Map.of("userId", recipientId), "/api/superadmin/campaigns/{id}/transfer", UUID.randomUUID())
                .andExpect(status().isNotFound());
        postAs(boss, Map.of(), "/api/superadmin/campaigns/{id}/transfer", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Не указан получатель"));

        // Одной операцией: бюджет вернулся владельцу, объявление у получателя и запущено на его деньги
        credit(recipientId, MIN_BUDGET);
        postAs(boss, Map.of("userId", recipientId, "budgetKopecks", MIN_BUDGET),
                "/api/superadmin/campaigns/{id}/transfer", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerId").value(recipientId))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.budgetKopecks").value(MIN_BUDGET));
        assertThat(balance(owner)).isEqualTo(MIN_BUDGET);
        assertThat(balance(recipient)).isZero();

        // Без бюджета: резерв возвращается владельцу, оффер ждёт денег нового на паузе
        postAs(boss, Map.of("userId", recipientId), "/api/superadmin/campaigns/{id}/transfer", second)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"))
                .andExpect(jsonPath("$.budgetKopecks").value(0));
        assertThat(balance(owner)).isEqualTo(2 * MIN_BUDGET);
        postAs(boss, Map.of("userId", recipientId), "/api/superadmin/campaigns/{id}/transfer", draft)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"));

        getAs(owner, "/api/campaigns/{id}", id).andExpect(status().isForbidden());
        getAs(owner, "/api/campaigns").andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)));
        getAs(recipient, "/api/campaigns").andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(3)));

        // Новый владелец выделяет бюджет из своего кошелька — объявление запускается само
        credit(recipientId, MIN_BUDGET);
        putAs(recipient, campaign("Передаю без бюджета", MIN_BUDGET), "/api/campaigns/{id}", second)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        assertThat(balance(recipient)).isZero();
        assertThat(balance(owner)).isEqualTo(2 * MIN_BUDGET);
    }

    @Test
    void transferAndCreatorResponseNeverBothWin() throws Exception {
        // Передача держит FOR UPDATE, отклик — FOR SHARE: либо отклик успел и передача видит его (409),
        // либо передача успела и отклик видит объявление на паузе у нового владельца (400). Обоих сразу не бывает
        int rounds = 5;
        String boss = superAdmin();
        String owner = fundedCustomer(rounds * MIN_BUDGET);
        long recipientId = meId(customer());
        String creator = creator();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < rounds; round++) {
                String id = activeCampaign(owner, "Гонка " + round, MIN_BUDGET).get("id").asText();
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> transfer = pool.submit(() -> {
                    start.await();
                    return postAs(boss, Map.of("userId", recipientId), "/api/superadmin/campaigns/{id}/transfer", id)
                            .status();
                });
                Future<Integer> response = pool.submit(() -> {
                    start.await();
                    return postAs(creator, Map.of("campaignId", id), "/api/applications").status();
                });
                start.countDown();
                int transferStatus = transfer.get(30, TimeUnit.SECONDS);
                int responseStatus = response.get(30, TimeUnit.SECONDS);

                assertThat(List.of(transferStatus, responseStatus)).as("раунд %d", round)
                        .isIn(List.of(200, 400), List.of(409, 201));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void broadcastsAreQueuedAndListed() {
        // Отдельный супер-админ: пробная рассылка уходит на его почту, общий вход супер-админа не трогаем
        String boss = staff(Role.SUPER_ADMIN);

        JsonNode reach = getAs(boss, "/api/superadmin/notifications/reach").andExpect(status().isOk()).json();
        assertThat(texts(reach, "role")).contains("CREATOR", "CUSTOMER");

        String title = "Новости " + UUID.randomUUID();
        Map<String, Object> request = new HashMap<>();
        request.put("audience", "CREATOR");
        request.put("channel", "TELEGRAM");
        request.put("title", "  " + title + "  ");
        request.put("text", "Появились новые офферы");
        request.put("buttonText", "Открыть");
        request.put("buttonUrl", "/app/board");
        JsonNode created = postAs(boss, request, "/api/superadmin/broadcasts").andExpect(status().isOk()).json();
        assertThat(created.get("status").asText()).isEqualTo("QUEUED");
        assertThat(created.get("title").asText()).isEqualTo(title);
        assertThat(created.get("audience").asText()).isEqualTo("CREATOR");

        JsonNode list = getAs(boss, "/api/superadmin/broadcasts").andExpect(status().isOk()).json();
        assertThat(texts(list, "title")).contains(title);

        // Пробная — только себе и без истории
        request.put("test", true);
        postAs(boss, request, "/api/superadmin/broadcasts")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Привяжите Telegram")));
        request.put("channel", "EMAIL");
        postAs(boss, request, "/api/superadmin/broadcasts").andExpect(status().isAccepted());
        JsonNode afterTest = getAs(boss, "/api/superadmin/broadcasts").andExpect(status().isOk()).json();
        assertThat(texts(afterTest, "title").stream().filter(title::equals)).hasSize(1);

        request.put("buttonUrl", "javascript:alert(1)");
        postAs(boss, request, "/api/superadmin/broadcasts")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Ссылка кнопки: путь /app/... или https://"));
    }

    @Test
    void moderatorRosterIsReplacedPausedAndRestored() {
        String boss = superAdmin();
        JsonNode initial = getAs(boss, "/api/superadmin/moderators").andExpect(status().isOk()).json();
        List<String> enabledBefore = new ArrayList<>();
        initial.get("moderators").forEach(m -> {
            if (m.get("enabled").asBoolean()) {
                enabledBefore.add(m.get("username").asText());
            }
        });
        String mine = "it_moder_" + UUID.randomUUID().toString().substring(0, 8).replace('-', '_');
        List<String> withMine = new ArrayList<>(enabledBefore);
        withMine.add("@" + mine.toUpperCase());

        try {
            JsonNode replaced = putAs(boss, Map.of("usernames", withMine), "/api/superadmin/moderators")
                    .andExpect(status().isOk())
                    .json();
            JsonNode added = find(replaced.get("moderators"), "username", mine);
            assertThat(added).isNotNull();
            assertThat(added.get("enabled").asBoolean()).isTrue();
            assertThat(added.get("linked").asBoolean()).isFalse();
            assertThat(added.get("active").asBoolean()).isTrue();

            JsonNode paused = patchAs(boss, Map.of("active", false), "/api/superadmin/moderators/{u}", "@" + mine)
                    .andExpect(status().isOk())
                    .json();
            assertThat(find(paused.get("moderators"), "username", mine).get("active").asBoolean()).isFalse();
            patchAs(boss, Map.of("active", true), "/api/superadmin/moderators/{u}", mine)
                    .andExpect(status().isOk());

            getAs(boss, "/api/superadmin/moderators/decisions?username={u}&limit=10", mine)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(0)));
            getAs(boss, "/api/superadmin/moderators/decisions").andExpect(status().isOk());

            patchAs(boss, Map.of("active", false), "/api/superadmin/moderators/{u}", "nobody_here_" + mine)
                    .andExpect(status().isNotFound());
            putAs(boss, Map.of("usernames", List.of("ok_name", "x!")), "/api/superadmin/moderators")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message", containsString("Не похоже на ник Telegram: x!")));
        } finally {
            putAs(boss, Map.of("usernames", enabledBefore), "/api/superadmin/moderators").andExpect(status().isOk());
        }
        JsonNode restored = getAs(boss, "/api/superadmin/moderators").andExpect(status().isOk()).json();
        assertThat(find(restored.get("moderators"), "username", mine).get("enabled").asBoolean()).isFalse();
    }

    @Test
    void superAdminSectionIsClosedToOtherRoles() {
        getAs(customer(), "/api/superadmin/dashboard").andExpect(status().isForbidden());
        getAs(staff(Role.ADMIN), "/api/superadmin/users").andExpect(status().isForbidden());
        getAs(staff(Role.FINANCE_MANAGER), "/api/superadmin/moderators").andExpect(status().isForbidden());
        getAs(null, "/api/superadmin/broadcasts").andExpect(status().isUnauthorized());
    }

    private long seriesSum(String boss, String field) {
        JsonNode series = getAs(boss, "/api/superadmin/dashboard/series?step=DAY&days=2&tz=UTC")
                .andExpect(status().isOk())
                .json();
        long sum = 0;
        for (JsonNode point : series.get("points")) {
            sum += point.get(field).asLong();
        }
        return sum;
    }
}
