package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import ru.trafficmarkering.model.Role;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Общая подготовка для бизнес-тестов креатора: заказчик с деньгами и запущенным объявлением,
 * креатор с привязанным аккаунтом площадки, ролик в отклике и замеры просмотров от анализатора.
 *
 * <p>Ролик через API в тестах не приложить: при подаче просмотры снимаются с площадки, а счётчики
 * площадок в тестах не настроены (сеть не трогаем). Поэтому ролик в отклик кладём прямо в базу —
 * ровно в том виде, в каком его оставляет подача, — а дальше всё идёт через HTTP.
 */
abstract class CreatorFlowSupport extends BusinessTest {

    /** Бюджет объявления по умолчанию: 10 000 $ */
    static final long BUDGET = 1_000_000L;
    /** Сколько супер-админ кладёт заказчику: хватает на несколько объявлений */
    static final long FUNDS = 10_000_000L;
    /** Ставка по умолчанию: 100 $ за 1000 просмотров */
    static final long RATE = 10_000L;

    static final String TRON = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE";

    /** Пользователь теста: токен для запросов и id для проверок в базе */
    record Actor(String token, long id, String email) {
    }

    Actor newCreator() {
        String email = uniqueEmail("creator");
        String token = register(email, "Креатор Тестов", Role.CREATOR, null);
        return new Actor(token, idOf(token), email);
    }

    Actor newCustomer() {
        String email = uniqueEmail("customer");
        String token = register(email, "Заказчик Тестов", Role.CUSTOMER, null);
        return new Actor(token, idOf(token), email);
    }

    Actor newStaff(Role role) {
        String token = staff(role);
        JsonNode me = getAs(token, "/api/auth/me").andExpect(status().isOk()).json();
        return new Actor(token, me.get("id").asLong(), me.get("email").asText());
    }

    long idOf(String token) {
        return getAs(token, "/api/auth/me").andExpect(status().isOk()).json().get("id").asLong();
    }

    /** Заказчик с деньгами на кошельке: супер-админ зачисляет их вручную (проводка ADMIN_CREDIT) */
    Actor fundedCustomer(long kopecks) {
        Actor customer = newCustomer();
        postAs(superAdmin(), Map.of("amountKopecks", kopecks, "txId", "it-credit-" + UUID.randomUUID(),
                        "comment", "Деньги на тест"),
                "/api/superadmin/users/{id}/wallet-credit", customer.id())
                .andExpect(status().isCreated());
        return customer;
    }

    /** Поля запущенного объявления «оплата за просмотры»; тест может переопределить любые */
    Map<String, Object> campaignFields() {
        Map<String, Object> body = new HashMap<>();
        body.put("title", "Оффер " + UUID.randomUUID().toString().substring(0, 6));
        body.put("description", "Снять обзор приложения");
        body.put("photoKey", "campaign-photos/" + UUID.randomUUID() + ".jpg");
        body.put("topic", "PRODUCT_CONTENT");
        body.put("ratePerThousandKopecks", RATE);
        body.put("budgetKopecks", BUDGET);
        body.put("platforms", List.of("YOUTUBE_SHORTS", "TIKTOK", "INSTAGRAM"));
        body.put("status", "ACTIVE");
        return body;
    }

    UUID launchCampaign(Actor customer, Map<String, Object> overrides) {
        Map<String, Object> body = campaignFields();
        body.putAll(overrides);
        JsonNode campaign = postAs(customer.token(), body, "/api/campaigns")
                .andExpect(status().isCreated()).json();
        return UUID.fromString(campaign.get("id").asText());
    }

    UUID launchCampaign(Actor customer) {
        return launchCampaign(customer, Map.of());
    }

    /** «Ссылка и промокод»: база 100 $, +50 $ за ссылку, +30 $ за промокод за 1000 просмотров */
    UUID launchSnapshotCampaign(Actor customer, Map<String, Object> overrides) {
        Map<String, Object> body = new HashMap<>();
        body.put("paymentModel", "SNAPSHOT");
        body.put("promoUrl", "https://promo.example.com/offer");
        body.put("promoCode", "OFFER2026");
        body.put("promoBenefit", "Скидка 10%");
        body.put("linkBonusPerThousandKopecks", 5_000L);
        body.put("promoBonusPerThousandKopecks", 3_000L);
        body.put("placementRetentionDays", 7);
        body.putAll(overrides);
        return launchCampaign(customer, body);
    }

    /** Взять оффер в работу без ролика: отклик IN_PROGRESS */
    UUID takeOffer(Actor creator, UUID campaignId) {
        JsonNode application = postAs(creator.token(), Map.of("campaignId", campaignId), "/api/applications")
                .andExpect(status().isCreated()).json();
        return UUID.fromString(application.get("id").asText());
    }

    /** Привязать аккаунт площадки в профиле креатора (OAuth-привязка, как после входа через площадку) */
    void connectAccount(Actor creator, String platform, Long followers) {
        jdbc.update("insert into social_account (id, user_id, platform, external_id, username, followers, "
                        + "access_token, status, connected_at, updated_at) "
                        + "values (?, ?, ?, ?, ?, ?, 'token', 'ACTIVE', now(), now())",
                UUID.randomUUID(), creator.id(), platform, "ext-" + UUID.randomUUID(), "creator" + creator.id(),
                followers);
    }

    /** Ссылка на ещё не поданный ролик YouTube Shorts */
    static String shortsUrl() {
        return "https://www.youtube.com/shorts/" + UUID.randomUUID().toString().replace("-", "").substring(0, 11);
    }

    /**
     * Ролик в отклике — как после подачи: площадка, ссылка, ключ ролика и статус «на рассмотрении».
     * Для обычного объявления — PENDING; для «ссылки и промокода» отклик остаётся IN_PROGRESS до подачи расчёта.
     */
    String putVideo(UUID applicationId, String status) {
        String url = shortsUrl();
        jdbc.update("update application set platform = 'YOUTUBE_SHORTS', video_url = ?, video_key = ?, status = ? "
                        + "where id = ?",
                url, "YOUTUBE_SHORTS:" + url.substring(url.lastIndexOf('/') + 1), status, applicationId);
        return url;
    }

    /** Отклик с роликом на рассмотрении у заказчика */
    UUID submittedApplication(Actor creator, UUID campaignId) {
        UUID id = takeOffer(creator, campaignId);
        putVideo(id, "PENDING");
        return id;
    }

    /** Внешний анализатор присылает замер просмотров по сервисному токену */
    Resp postViews(UUID applicationId, long views, Map<String, Long> countryViews) {
        Map<String, Object> body = new HashMap<>();
        body.put("views", views);
        if (countryViews != null) {
            body.put("countryViews", countryViews);
        }
        return patchAs(SERVICE_TOKEN, body, "/api/tech/applications/{id}/views", applicationId);
    }

    /** Время идёт и для одобрения, и для уже сделанных замеров. */
    void ageApprovedWork(UUID applicationId, Duration age) {
        ageSnapshots(applicationId, age);
        jdbc.update("""
                update application a set moderated_at = greatest(moderated_at - (? * interval '1 second'),
                   (select max(captured_at) from application_view_snapshot s where s.application_id = a.id))
                where id = ? and moderated_at is not null
                """, age.getSeconds(), applicationId);
    }

    /** Сдвинуть только замеры. Дату одобрения не меняем. */
    void ageSnapshots(UUID applicationId, Duration age) {
        jdbc.update("update application_view_snapshot set captured_at = captured_at - (? * interval '1 second') "
                + "where application_id = ?", age.getSeconds(), applicationId);
    }

    Resp decide(Actor actor, UUID applicationId, String status, String reason) {
        Map<String, Object> body = new HashMap<>();
        body.put("status", status);
        if (reason != null) {
            body.put("reason", reason);
        }
        return patchAs(actor.token(), body, "/api/applications/{id}/status", applicationId);
    }

    Resp moderate(Actor admin, UUID applicationId, String status, String reason) {
        Map<String, Object> body = new HashMap<>();
        body.put("status", status);
        if (reason != null) {
            body.put("reason", reason);
        }
        return patchAs(admin.token(), body, "/api/admin/moderation/applications/{id}", applicationId);
    }

    /** Отклик креатора из его списка «Мои отклики» */
    JsonNode myApplication(Actor creator, UUID applicationId) {
        for (JsonNode application : getAs(creator.token(), "/api/applications/my").andExpect(status().isOk()).json()) {
            if (application.get("id").asText().equals(applicationId.toString())) {
                return application;
            }
        }
        throw new AssertionError("Отклика " + applicationId + " нет в списке креатора");
    }

    long longColumn(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value != null ? value : 0L;
    }

    String stringColumn(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }

    static Timestamp ago(Duration duration) {
        return Timestamp.from(Instant.now().minus(duration));
    }
}
