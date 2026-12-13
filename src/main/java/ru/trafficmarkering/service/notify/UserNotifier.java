package ru.trafficmarkering.service.notify;

import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import ru.trafficmarkering.model.User;

/**
 * Уведомление человеку о событии на площадке — издатель. Ничего не пишет и не отправляет сам: публикует
 * {@link UserNotificationEvent}, а {@link UserNotificationListener} ставит таску NOTIFICATION уже после коммита
 * бизнес-транзакции. Так откат события не оставляет уведомления, а сбой уведомления не откатывает событие
 */
@Service
@RequiredArgsConstructor
public class UserNotifier {

    private final ApplicationEventPublisher events;

    public void notify(User user, String title, String text, String buttonText, String path) {
        if (user == null || user.getId() == null) {
            return;
        }
        events.publishEvent(new UserNotificationEvent(user.getId(), user.getUsername(), title, text, buttonText, path));
    }
}
