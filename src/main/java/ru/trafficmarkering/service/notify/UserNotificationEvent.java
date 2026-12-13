package ru.trafficmarkering.service.notify;

/**
 * Событие «человеку надо сообщить». Публикует {@link UserNotifier}, обрабатывает {@link UserNotificationListener}.
 * Несёт id и логин, а не сущность User: подписчик срабатывает после коммита, когда сущность уже отсоединена
 */
public record UserNotificationEvent(Long userId,
                                    String username,
                                    String title,
                                    String text,
                                    String buttonText,
                                    String path) {
}
