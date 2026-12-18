package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Объявление заказчика от черновика до завершения: деньги резервируются из кошелька и возвращаются в него */
class CampaignLifecycleBusinessTest extends CustomerMoneySupport {

    @Test
    void publishedCampaignReservesBudgetAndReleasesItBack() {
        String customer = fundedCustomer(3 * MIN_BUDGET);

        JsonNode campaign = activeCampaign(customer, "Ролик про игру", 2 * MIN_BUDGET);
        String id = campaign.get("id").asText();
        String publicId = campaign.get("publicId").asText();
        assertThat(campaign.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(campaign.get("budgetKopecks").asLong()).isEqualTo(2 * MIN_BUDGET);
        assertThat(campaign.get("remainingKopecks").asLong()).isEqualTo(2 * MIN_BUDGET);
        assertThat(campaign.get("spentKopecks").asLong()).isZero();
        assertThat(campaign.get("topic").asText()).isEqualTo("GAMES_CS_DOTA");
        assertThat(campaign.get("photoUrl").asText()).isNotBlank();
        assertThat(campaign.get("paymentModel").asText()).isEqualTo("CONTINUOUS");
        assertThat(campaign.get("acceptingApplications").asBoolean()).isTrue();

        JsonNode wallet = wallet(customer);
        assertThat(wallet.get("balanceKopecks").asLong()).isEqualTo(MIN_BUDGET);
        assertThat(wallet.get("allocatedKopecks").asLong()).isEqualTo(2 * MIN_BUDGET);
        JsonNode allocation = find(operations(customer), "type", "ALLOCATION");
        assertThat(allocation.get("amountKopecks").asLong()).isEqualTo(-2 * MIN_BUDGET);
        assertThat(allocation.at("/destination/campaignPublicId").asText()).isEqualTo(publicId);

        // Бюджет подняли — ещё резерв; опустили — возврат в кошелёк
        Map<String, Object> body = campaign("Ролик про игру", 3 * MIN_BUDGET);
        putAs(customer, body, "/api/campaigns/{id}", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.budgetKopecks").value(3 * MIN_BUDGET))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        assertThat(balance(customer)).isZero();

        body.put("budgetKopecks", MIN_BUDGET);
        putAs(customer, body, "/api/campaigns/{id}", id).andExpect(status().isOk());
        assertThat(balance(customer)).isEqualTo(2 * MIN_BUDGET);
        assertThat(texts(operations(customer), "type"))
                .containsExactly("RELEASE", "ALLOCATION", "ALLOCATION", "ADMIN_CREDIT");

        // Пауза, назад в черновик нельзя, завершение
        patchAs(customer, Map.of("status", "PAUSED"), "/api/campaigns/{id}/status", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"))
                .andExpect(jsonPath("$.statusDescription").value("На паузе"));
        patchAs(customer, Map.of("status", "DRAFT"), "/api/campaigns/{id}/status", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("нельзя вернуть в черновик")));
        patchAs(customer, Map.of(), "/api/campaigns/{id}/status", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Статус обязателен"));
        patchAs(customer, Map.of("status", "COMPLETED"), "/api/campaigns/{id}/status", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        // Откликов нет — объявление удаляется, весь бюджет возвращается
        getAs(customer, "/api/campaigns/{id}/applications", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        deleteAs(customer, "/api/campaigns/{id}", id).andExpect(status().isNoContent());
        assertThat(balance(customer)).isEqualTo(3 * MIN_BUDGET);
        JsonNode release = operations(customer).get(0);
        assertThat(release.get("type").asText()).isEqualTo("RELEASE");
        assertThat(release.get("amountKopecks").asLong()).isEqualTo(MIN_BUDGET);
        assertThat(release.get("subtitle").asText()).isEqualTo("Удалено объявление «Ролик про игру»");
        getAs(customer, "/api/campaigns/{id}", id).andExpect(status().isNotFound());
        getAs(customer, "/api/campaigns").andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void customerHasOneUnfinishedDraftFilledStepByStep() {
        String customer = customer();

        JsonNode draft = postAs(customer, null, "/api/campaigns/drafts").andExpect(status().isOk()).json();
        String id = draft.get("id").asText();
        assertThat(draft.get("status").asText()).isEqualTo("DRAFT");
        assertThat(draft.get("platforms").size()).isEqualTo(3);
        assertThat(draft.get("viewRegion").asText()).isEqualTo("WORLD");
        assertThat(draft.get("viewRegionDescription").asText()).isEqualTo("Весь мир");

        // Второй черновик не заводится: возвращается тот же, а явное создание — 409
        postAs(customer, null, "/api/campaigns/drafts")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
        postAs(customer, Map.of("title", "Ещё один"), "/api/campaigns")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("незаконченный черновик")));

        // Черновик сохраняется частично, запустить его неполным нельзя
        putAs(customer, Map.of("title", "  Шаг первый  "), "/api/campaigns/{id}", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Шаг первый"))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.budgetKopecks").doesNotExist());
        patchAs(customer, Map.of("status", "ACTIVE"), "/api/campaigns/{id}/status", id)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Не заполнено: описание, обложка")));

        // Начать заново — прежний черновик удаляется
        String restarted = postAs(customer, null, "/api/campaigns/drafts?restart=true")
                .andExpect(status().isOk())
                .json().get("id").asText();
        assertThat(restarted).isNotEqualTo(id);
        getAs(customer, "/api/campaigns/{id}", id).andExpect(status().isNotFound());

        // Заполненный черновик без бюджета запускается и встаёт на паузу до денег
        putAs(customer, campaign("Готово к запуску", 0L), "/api/campaigns/{id}", restarted)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"));
        patchAs(customer, Map.of("status", "ACTIVE"), "/api/campaigns/{id}/status", restarted)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"))
                .andExpect(jsonPath("$.statusDescription").value("На паузе — ждёт бюджета"));
        getAs(customer, "/api/campaigns").andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)));
    }

    @Test
    void pausedForBudgetCampaignStartsWhenBudgetAppears() {
        String customer = customer();
        Map<String, Object> body = campaign("Ждёт бюджета", 0L);
        body.put("status", "ACTIVE");
        String id = postAs(customer, body, "/api/campaigns")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PAUSED"))
                .json().get("id").asText();

        // Денег в кошельке нет — бюджет не выделить
        putAs(customer, campaign("Ждёт бюджета", MIN_BUDGET), "/api/campaigns/{id}", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("Свободных средств не хватает")));

        credit(meId(customer), MIN_BUDGET);
        putAs(customer, campaign("Ждёт бюджета", MIN_BUDGET), "/api/campaigns/{id}", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        assertThat(balance(customer)).isZero();

        // Бюджет обнулили у запущенного — оно снова на паузе, деньги вернулись
        putAs(customer, campaign("Ждёт бюджета", 0L), "/api/campaigns/{id}", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));
        assertThat(balance(customer)).isEqualTo(MIN_BUDGET);
    }

    @Test
    void launchRulesAreChecked() {
        String customer = fundedCustomer(MIN_BUDGET);

        Map<String, Object> small = campaign("Маленький бюджет", MIN_BUDGET - 1);
        small.put("status", "ACTIVE");
        postAs(customer, small, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Минимальный бюджет объявления")));

        Map<String, Object> tooExpensive = campaign("Дороже кошелька", MIN_BUDGET + 1);
        tooExpensive.put("status", "ACTIVE");
        postAs(customer, tooExpensive, "/api/campaigns")
                .andExpect(status().isConflict());

        Map<String, Object> negative = campaign("Минус", -1L);
        postAs(customer, negative, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Бюджет не может быть отрицательным"));

        Map<String, Object> foreignPhoto = campaign("Чужое фото", MIN_BUDGET);
        foreignPhoto.put("photoKey", "avatars/me.png");
        postAs(customer, foreignPhoto, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Ключ фотографии")));

        Map<String, Object> unknownTopic = campaign("Нет тематики", MIN_BUDGET);
        unknownTopic.put("topic", "NO_SUCH_TOPIC");
        postAs(customer, unknownTopic, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Тематика не найдена: NO_SUCH_TOPIC"));

        Map<String, Object> backwards = campaign("Наоборот", MIN_BUDGET);
        backwards.put("startsAt", "2027-02-01T00:00:00Z");
        backwards.put("endsAt", "2027-01-01T00:00:00Z");
        postAs(customer, backwards, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("раньше его начала")));

        Map<String, Object> badLink = campaign("Плохая ссылка", MIN_BUDGET);
        badLink.put("materials", List.of(Map.of("kind", "LINK", "url", "ftp://files")));
        postAs(customer, badLink, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("http:// или https://")));

        Map<String, Object> badFile = campaign("Плохой файл", MIN_BUDGET);
        badFile.put("materials", List.of(Map.of("kind", "FILE", "fileKey", "campaign-photos/x.pdf")));
        postAs(customer, badFile, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Ключ файла не из загрузки материалов")));

        Map<String, Object> twice = campaign("Две одинаковые", MIN_BUDGET);
        twice.put("contentRates", List.of(Map.of("name", "Обзоры", "ratePerThousandKopecks", 100_00L),
                Map.of("name", " обзоры ", "ratePerThousandKopecks", 200_00L)));
        postAs(customer, twice, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Тематика указана дважды")));

        // Ни одна попытка не тронула кошелёк и не оставила объявлений
        assertThat(balance(customer)).isEqualTo(MIN_BUDGET);
        getAs(customer, "/api/campaigns").andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void campaignKeepsMaterialsContentRatesAndPromoTerms() {
        String customer = fundedCustomer(MIN_BUDGET);
        Map<String, Object> body = campaign("Ссылка и промокод", MIN_BUDGET);
        body.put("status", "ACTIVE");
        body.put("paymentModel", "SNAPSHOT");
        body.put("linkBonusPerThousandKopecks", 30_00L);
        body.put("promoBonusPerThousandKopecks", 20_00L);
        // Без ссылки и кода надбавки за них не предложить
        postAs(customer, body, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("рекламная ссылка, промокод")));

        body.put("promoUrl", "http://example.com/app");
        postAs(customer, body, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Рекламная ссылка должна начинаться с https://"));
        body.put("promoUrl", "https://example.com/app?utm_source=offer");
        body.put("promoCode", "bad code");
        postAs(customer, body, "/api/campaigns")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Промокод — от 2 до 64")));

        body.put("promoCode", "OFFER20");
        body.put("promoBenefit", "−20% на первый месяц");
        body.put("maxRewardPerVideoKopecks", 5_000_00L);
        body.put("contentRates", List.of(
                Map.of("name", "Обзор", "ratePerThousandKopecks", 120_00L, "topicCode", "GAMES_CS_DOTA"),
                Map.of("name", "Нарезка  от  руки", "ratePerThousandKopecks", 180_00L)));
        body.put("materials", List.of(
                Map.of("kind", "LINK", "url", "https://disk.example.com/brief"),
                Map.of("kind", "FILE", "fileKey", "campaign-materials/it/brief.pdf", "contentType", "application/pdf",
                        "sizeBytes", 1024)));
        JsonNode created = postAs(customer, body, "/api/campaigns").andExpect(status().isCreated()).json();
        String id = created.get("id").asText();

        assertThat(created.get("paymentModel").asText()).isEqualTo("SNAPSHOT");
        assertThat(created.get("offersLink").asBoolean()).isTrue();
        assertThat(created.get("offersPromo").asBoolean()).isTrue();
        assertThat(created.get("promoCode").asText()).isEqualTo("OFFER20");
        assertThat(created.get("placementRetentionDays").asInt()).isEqualTo(7);
        // Общая ставка — наибольшая из ставок тематик, названия из справочника берутся как есть
        assertThat(created.get("ratePerThousandKopecks").asLong()).isEqualTo(180_00L);
        assertThat(texts(created.get("contentRates"), "name")).containsExactly("Игры (кс, дота2)", "Нарезка от руки");
        assertThat(created.at("/contentRates/0/topicCode").asText()).isEqualTo("GAMES_CS_DOTA");
        assertThat(texts(created.get("materials"), "kind")).containsExactly("LINK", "FILE");
        assertThat(created.at("/materials/0/title").asText()).isEqualTo("https://disk.example.com/brief");
        assertThat(created.at("/materials/1/title").asText()).isEqualTo("brief.pdf");
        assertThat(created.at("/materials/1/url").asText()).isNotBlank();

        // Снова в обычную оплату — промо-условия очищаются
        Map<String, Object> plain = campaign("Ссылка и промокод", MIN_BUDGET);
        plain.put("paymentModel", "CONTINUOUS");
        putAs(customer, plain, "/api/campaigns/{id}", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentModel").value("CONTINUOUS"))
                .andExpect(jsonPath("$.promoUrl").doesNotExist())
                .andExpect(jsonPath("$.contentRates", hasSize(0)))
                .andExpect(jsonPath("$.materials", hasSize(0)))
                .andExpect(jsonPath("$.ratePerThousandKopecks").value(150_00L));
        assertThat(balance(customer)).isZero();
    }

    @Test
    void benchmarksAndTopicDictionary() {
        String customer = customer();

        JsonNode benchmarks = getAs(customer, "/api/campaigns/benchmarks").andExpect(status().isOk()).json();
        assertThat(benchmarks.get("minBudgetKopecks").asLong()).isEqualTo(MIN_BUDGET);
        assertThat(benchmarks.has("maxPayoutBudgetPercent")).isFalse();
        assertThat(benchmarks.get("medianRatePerThousandKopecks").asLong()).isPositive();
        assertThat(benchmarks.get("topics").size()).isBetween(1, 10);

        JsonNode found = getAs(customer, "/api/campaigns/topics?query={q}&limit=50", "  ИГРЫ (кс").andExpect(status().isOk()).json();
        assertThat(texts(found, "code")).contains("GAMES_CS_DOTA");
        assertThat(found.size()).isLessThanOrEqualTo(20);
        JsonNode popular = getAs(customer, "/api/campaigns/topics?limit=0").andExpect(status().isOk()).json();
        assertThat(popular.size()).isEqualTo(1);

        String unique = "кулинария тест " + UUID.randomUUID().toString().substring(0, 6).replaceAll("[^a-f]", "к");
        JsonNode created = postAs(customer, Map.of("name", "  " + unique + "  "), "/api/campaigns/topics")
                .andExpect(status().isOk())
                .json();
        assertThat(created.get("description").asText()).isEqualTo("К" + unique.substring(1));
        assertThat(created.get("averageRatePerThousandKopecks").isNull()).isTrue();
        assertThat(created.get("recommendedRatePerThousandKopecks").isNull()).isTrue();
        // Та же тематика в другом регистре — без дубля
        postAs(customer, Map.of("name", unique.toUpperCase()), "/api/campaigns/topics")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(created.get("code").asText()));
        getAs(customer, "/api/campaigns/topics?query={q}", unique)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].code").value(created.get("code").asText()));

        postAs(customer, Map.of("name", "к"), "/api/campaigns/topics")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("хотя бы 2 символа")));
        postAs(customer, Map.of("name", "<script>"), "/api/campaigns/topics")
                .andExpect(status().isBadRequest());
        postAs(customer, Map.of("name", " "), "/api/campaigns/topics")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Введите название тематики"));
    }

    @Test
    void campaignBelongsToItsCustomerButAdminSeesAny() {
        String owner = fundedCustomer(MIN_BUDGET);
        String id = activeCampaign(owner, "Только моё", MIN_BUDGET).get("id").asText();
        String stranger = customer();

        getAs(stranger, "/api/campaigns/{id}", id).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Это чужое объявление"));
        putAs(stranger, campaign("Захват", MIN_BUDGET), "/api/campaigns/{id}", id).andExpect(status().isForbidden());
        patchAs(stranger, Map.of("status", "PAUSED"), "/api/campaigns/{id}/status", id).andExpect(status().isForbidden());
        deleteAs(stranger, "/api/campaigns/{id}", id).andExpect(status().isForbidden());
        getAs(stranger, "/api/campaigns/{id}", UUID.randomUUID()).andExpect(status().isNotFound());
        getAs(stranger, "/api/campaigns").andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)));

        String admin = staff(Role.ADMIN);
        getAs(admin, "/api/campaigns/{id}", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Только моё"))
                .andExpect(jsonPath("$.customerName").value("Заказчик"));
        getAs(admin, "/api/campaigns/{id}/applications", id).andExpect(status().isOk());
        patchAs(admin, Map.of("status", "PAUSED"), "/api/campaigns/{id}/status", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));
        getAs(admin, "/api/campaigns/{id}", UUID.randomUUID()).andExpect(status().isNotFound());

        // Креатору раздел объявлений закрыт
        getAs(creator(), "/api/campaigns").andExpect(status().isForbidden());
        assertThat(balance(owner)).isZero();
    }
}
