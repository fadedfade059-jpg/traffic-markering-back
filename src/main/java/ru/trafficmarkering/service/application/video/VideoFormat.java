package ru.trafficmarkering.service.application.video;

/** Числа в текстах ошибок для креатора. */
final class VideoFormat {

    private VideoFormat() {
    }

    /** 45 → «45 сек», 90 → «1 мин 30 сек», 120 → «2 мин». */
    static String seconds(long total) {
        long minutes = total / 60;
        long seconds = total % 60;
        if (minutes == 0) {
            return seconds + " сек";
        }
        return seconds == 0 ? minutes + " мин" : minutes + " мин " + seconds + " сек";
    }

    /** 12500 → «12 500». */
    static String count(long value) {
        return String.format("%,d", value).replace(',', ' ');
    }
}
