package ru.trafficmarkering.service.application.video;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class VideoFormatTest {

    @Test
    void seconds() {
        assertThat(VideoFormat.seconds(0)).isEqualTo("0 сек");
        assertThat(VideoFormat.seconds(59)).isEqualTo("59 сек");
        assertThat(VideoFormat.seconds(60)).isEqualTo("1 мин");
        assertThat(VideoFormat.seconds(61)).isEqualTo("1 мин 1 сек");
        assertThat(VideoFormat.seconds(3600)).isEqualTo("60 мин");
    }

    @Test
    void count() {
        assertThat(VideoFormat.count(0)).isEqualTo("0");
        assertThat(VideoFormat.count(999)).isEqualTo("999");
        assertThat(VideoFormat.count(1_000)).isEqualTo("1 000");
        assertThat(VideoFormat.count(12_345_678)).isEqualTo("12 345 678");
    }
}
