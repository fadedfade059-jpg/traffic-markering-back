package ru.trafficmarkering.model.campaign;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.application.Platform;

import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CampaignModelGapsTest {

    private static Campaign filledSnapshot() {
        return Campaign.builder()
                .title("Обзор").description("Снять ролик").photoKey("campaign-photos/1.png")
                .topic(CampaignTopic.builder().code("TECH").name("Технологии").build())
                .platforms(EnumSet.of(Platform.TIKTOK))
                .ratePerThousandKopecks(100_00L).budgetKopecks(0L)
                .paymentModel(PaymentModel.SNAPSHOT)
                .build();
    }

    @Test
    @DisplayName("«Ссылка и промокод»: надбавка без ссылки или кода не даёт запустить объявление")
    void snapshotNeedsLinkAndCodeForBonuses() {
        Campaign campaign = filledSnapshot();
        assertThat(campaign.missingForLaunch()).isEmpty();

        campaign.setLinkBonusPerThousandKopecks(20_00L);
        campaign.setPromoBonusPerThousandKopecks(10_00L);
        assertThat(campaign.missingForLaunch()).containsExactly("рекламная ссылка", "промокод");
        assertThat(campaign.offersLink()).isFalse();
        assertThat(campaign.offersPromo()).isFalse();

        campaign.setPromoUrl("https://brand.ru");
        campaign.setPromoCode(" ");
        assertThat(campaign.missingForLaunch()).containsExactly("промокод");
        assertThat(campaign.offersLink()).isTrue();

        campaign.setPromoCode("SALE");
        assertThat(campaign.missingForLaunch()).isEmpty();
        assertThat(campaign.offersPromo()).isTrue();
        assertThat(campaign.linkBonus()).isEqualTo(20_00L);
        assertThat(campaign.promoBonus()).isEqualTo(10_00L);
    }

    @Test
    @DisplayName("Ставка тематики по имени: без имени или без ставок — пусто")
    void contentRateLookup() {
        Campaign campaign = Campaign.builder().build();
        assertThat(campaign.contentRate("Игры")).isEmpty();
        campaign.getContentRates().add(new CampaignContentRate("Игры", 50_00L, null));
        assertThat(campaign.contentRate(null)).isEmpty();
        assertThat(campaign.contentRate("  игры ")).map(CampaignContentRate::getRatePerThousandKopecks).contains(50_00L);
    }

    @Test
    @DisplayName("Материалы: что открывается в браузере, а что только скачивается")
    void materialOpensInBrowser() {
        assertThat(material(null).opensInBrowser()).isFalse();
        assertThat(material("application/pdf").opensInBrowser()).isTrue();
        assertThat(material("IMAGE/PNG").opensInBrowser()).isTrue();
        assertThat(material("image/svg+xml").opensInBrowser()).isFalse();
        assertThat(material("video/mp4").opensInBrowser()).isTrue();
        assertThat(material("audio/mpeg").opensInBrowser()).isTrue();
        assertThat(material("application/zip").opensInBrowser()).isFalse();
        assertThat(material("application/zip").isFile()).isTrue();
        assertThat(MaterialKind.LINK.getDescription()).isEqualTo("Ссылка");
    }

    @Test
    @DisplayName("Регион СНГ: список стран и учёт просмотров только из них")
    void regionCountries() {
        assertThat(ViewRegion.CIS.getCountries()).contains("RU", "KZ").doesNotContain("US");
        assertThat(ViewRegion.WORLD.getCountries()).isEmpty();
        assertThat(ViewRegion.CIS.covers("ru")).isTrue();
        assertThat(ViewRegion.CIS.covers(null)).isFalse();
        assertThat(List.of(ViewRegion.values())).containsExactly(ViewRegion.CIS, ViewRegion.WORLD);
    }

    private static CampaignMaterial material(String contentType) {
        return CampaignMaterial.builder().kind(MaterialKind.FILE).contentType(contentType).build();
    }
}
