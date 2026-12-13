package ru.trafficmarkering.service.notify;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.dto.notify.NotificationPayload;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.service.task.TaskAdder;

/**
 * Подписчик на {@link UserNotificationEvent}: привязан Telegram — пишет бот, нет — письмо на почту. Отправка —
 * таской NOTIFICATION, уходит в фоне. Срабатывает только после коммита транзакции события (без транзакции — сразу)
 * и пишет таску в своей транзакции: откатилось событие — уведомления нет, сбой здесь событие не трогает
 */
@Slf4j
@Component
public class UserNotificationListener {

    private final StudioProfileRepository profiles;
    private final TaskAdder tasks;
    private final TransactionTemplate newTransaction;

    public UserNotificationListener(StudioProfileRepository profiles,
                                    TaskAdder tasks,
                                    PlatformTransactionManager transactionManager) {
        this.profiles = profiles;
        this.tasks = tasks;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onNotification(UserNotificationEvent event) {
        try {
            newTransaction.executeWithoutResult(status -> enqueue(event));
        } catch (RuntimeException e) {
            // Событие уже закоммичено: потерянное уведомление не повод отдавать пользователю ошибку
            log.error("Не удалось поставить уведомление пользователю {}", event.userId(), e);
        }
    }

    void enqueue(UserNotificationEvent event) {
        Long chatId = profiles.findById(event.userId()).map(p -> p.getTelegramId()).orElse(null);
        String email = BroadcastService.emailOf(event.username());
        if (chatId == null && email == null) {
            return;
        }
        tasks.addTask(NotificationPayload.builder()
                .chatId(chatId)
                .email(chatId == null ? email : null)
                .title(event.title())
                .text(event.text())
                .buttonText(event.buttonText())
                .buttonUrl(event.path())
                .build());
    }
}
