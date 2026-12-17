package ru.trafficmarkering.model.application;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApplicationModelGapsTest {

    @Test
    @DisplayName("Надбавка из пути ручки: link/promo в любом регистре, прочее — null")
    void placementKindFromPath() {
        assertThat(PlacementKind.fromPath(" Link ")).isEqualTo(PlacementKind.LINK);
        assertThat(PlacementKind.fromPath("PROMO")).isEqualTo(PlacementKind.PROMO);
        assertThat(PlacementKind.fromPath("bonus")).isNull();
        assertThat(PlacementKind.fromPath(null)).isNull();
    }

    @Test
    @DisplayName("Промокод-надбавка создаётся лениво и снимается выбором")
    void promoPlacementLazyAndDeselect() {
        Application application = Application.builder().build();
        Placement promo = application.promo();
        assertThat(promo).isSameAs(application.placement(PlacementKind.PROMO));
        assertThat(promo.state()).isEqualTo(PlacementState.NOT_SELECTED);

        promo.resubmit("placement-proofs/1.png", "https://t.me/x");
        assertThat(promo.state()).isEqualTo(PlacementState.PENDING);
        promo.deselect();
        assertThat(promo.state()).isEqualTo(PlacementState.NOT_SELECTED);
    }

    @Test
    @DisplayName("Битая колонка просмотров по странам — понятная ошибка")
    void brokenCountryViewsJson() {
        assertThatThrownBy(() -> new CountryViewsConverter().convertToEntityAttribute("[1,2"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Не удалось прочитать просмотры по странам: [1,2");
    }
}
