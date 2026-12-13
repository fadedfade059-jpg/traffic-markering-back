package ru.trafficmarkering.service.application.video;

/**
 * Проверка ролика, который креатор подаёт на объявление: и обычным откликом, и работой «ссылка и промокод».
 */
public interface VideoValidator {

    /**
     * Проверяет ролик по условиям объявления.
     *
     * @return площадка, полная ссылка и ключ ролика — то, что ляжет в отклик
     * @throws org.springframework.web.server.ResponseStatusException ролик не подходит; причина — текст для креатора
     */
    CheckedVideo check(VideoSubmission submission);
}
