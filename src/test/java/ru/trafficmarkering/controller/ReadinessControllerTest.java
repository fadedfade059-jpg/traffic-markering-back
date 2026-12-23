package ru.trafficmarkering.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReadinessControllerTest {
    @Test
    void exposesOnlyReadinessWithoutCachingOrServiceDetails() {
        var availability = mock(ApplicationAvailability.class);
        var controller = new ReadinessController(availability);
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC,
                ReadinessState.ACCEPTING_TRAFFIC);
        assertThat(controller.ready().getStatusCode().value()).isEqualTo(503);
        var ready = controller.ready();
        assertThat(ready.getStatusCode().value()).isEqualTo(200);
        assertThat(ready.getBody()).isNull();
        assertThat(ready.getHeaders().getCacheControl()).isEqualTo("no-store");
    }
}
