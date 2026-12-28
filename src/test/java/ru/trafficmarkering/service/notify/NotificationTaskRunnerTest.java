package ru.trafficmarkering.service.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.email.EmailService;
import ru.trafficmarkering.dto.notify.BroadcastPayload;
import ru.trafficmarkering.dto.notify.NotificationPayload;
import ru.trafficmarkering.model.task.Task;
import ru.trafficmarkering.model.task.TaskStatus;
import ru.trafficmarkering.model.task.TaskType;
import ru.trafficmarkering.repository.BroadcastRepository;
import ru.trafficmarkering.repository.GetterTaskByStatus;
import ru.trafficmarkering.repository.SaverTask;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NotificationTaskRunnerTest {

    private final ObjectMapper json = new ObjectMapper();
    private GetterTaskByStatus queue;
    private SaverTask saver;
    private NotificationSender sender;
    private BroadcastService broadcastService;
    private BroadcastRepository broadcasts;
    private NotificationTaskRunner runner;

    @BeforeEach
    void setUp() {
        queue = mock(GetterTaskByStatus.class);
        saver = mock(SaverTask.class);
        sender = mock(NotificationSender.class);
        broadcastService = mock(BroadcastService.class);
        broadcasts = mock(BroadcastRepository.class);
        runner = new NotificationTaskRunner(queue, saver, json, sender, broadcastService, broadcasts, 7);
        when(queue.getByTaskTypeAndStatus(any(), any(), anyInt())).thenReturn(List.of());
    }

    @Test
    void privateStudioLeavesSavedBroadcastsAndNotificationsUntouched() throws Exception {
        var env = new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_ID", DeliveryGuard.DEVELOPMENT)
                .withProperty("offer.delivery.studio-only", "true")
                .withProperty("offer.delivery.test-chats", "555");
        ReflectionTestUtils.setField(runner, "guard", new DeliveryGuard(env));
        Task broadcast = task(new BroadcastPayload(3L));
        Task message = task(NotificationPayload.builder().chatId(555L).title("QA").build());
        when(queue.getByTaskTypeAndStatus(TaskType.BROADCAST, TaskStatus.NEW, 1)).thenReturn(List.of(broadcast));
        when(queue.getByTaskTypeAndStatus(TaskType.NOTIFICATION, TaskStatus.NEW, 7)).thenReturn(List.of(message));

        runner.run();

        verifyNoInteractions(queue, saver, sender, broadcastService, broadcasts);
        assertThat(broadcast.getStatus()).isEqualTo(TaskStatus.NEW);
        assertThat(message.getStatus()).isEqualTo(TaskStatus.NEW);
    }

    private Task task(Object payload) throws Exception {
        return Task.builder().status(TaskStatus.NEW).payload(json.writeValueAsString(payload)).build();
    }

    @Test
    @DisplayName("Проход: одна рассылка раскладывается, пачка уведомлений нужного размера отправляется")
    void runExpandsBroadcastAndSendsBatch() throws Exception {
        Task broadcast = task(new BroadcastPayload(3L));
        Task message = task(NotificationPayload.builder().chatId(1L).title("t").text("x").build());
        when(queue.getByTaskTypeAndStatus(TaskType.BROADCAST, TaskStatus.NEW, 1)).thenReturn(List.of(broadcast));
        when(queue.getByTaskTypeAndStatus(TaskType.NOTIFICATION, TaskStatus.NEW, 7)).thenReturn(List.of(message));

        runner.run();

        verify(broadcastService).expand(3L);
        assertThat(broadcast.getStatus()).isEqualTo(TaskStatus.DONE);
        verify(sender).send(any(NotificationPayload.class));
        assertThat(message.getStatus()).isEqualTo(TaskStatus.DONE);
        assertThat(message.getComment()).isNull();
        verify(saver).save(broadcast);
        verify(saver).save(message);
        // Уведомление о событии, не рассылка — счётчики рассылки не трогаем
        verify(broadcasts, never()).addResults(anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("Сбой разложения рассылки помечает таску FAILED с текстом ошибки")
    void expandFailureMarksFailed() throws Exception {
        Task broadcast = task(new BroadcastPayload(3L));
        when(queue.getByTaskTypeAndStatus(TaskType.BROADCAST, TaskStatus.NEW, 1)).thenReturn(List.of(broadcast));
        doThrow(new IllegalStateException("база легла")).when(broadcastService).expand(3L);

        runner.run();

        assertThat(broadcast.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(broadcast.getComment()).isEqualTo("база легла");
    }

    @Test
    @DisplayName("Сбой самой очереди не роняет планировщик")
    void queueFailureSwallowed() {
        when(queue.getByTaskTypeAndStatus(TaskType.BROADCAST, TaskStatus.NEW, 1))
                .thenThrow(new IllegalStateException("нет соединения"));

        runner.run();

        verify(saver, never()).save(any());
    }

    @Test
    @DisplayName("Битый JSON: таска FAILED с пометкой «Некорректная таска»")
    void malformedPayload() {
        Task broken = Task.builder().status(TaskStatus.NEW).payload("{not json").build();

        runner.send(broken);

        assertThat(broken.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(broken.getComment()).startsWith("Некорректная таска: ");
        verify(sender, never()).send(any());
    }

    @Test
    @DisplayName("Успешная доставка по рассылке увеличивает счётчик отправленных")
    void broadcastSuccessCounted() throws Exception {
        Task message = task(NotificationPayload.builder().email("a@x.ru").broadcastId(4L).build());

        runner.send(message);

        assertThat(message.getStatus()).isEqualTo(TaskStatus.DONE);
        verify(broadcasts).addResults(4L, 1, 0);
        verify(broadcasts).finishIfComplete(4L);
    }

    @Test
    @DisplayName("Прочая ошибка Telegram и любая другая ошибка: FAILED, длинный текст обрезается до 1000")
    void otherErrorsFailAndTruncate() throws Exception {
        doThrow(new TelegramClient.TelegramException(400, "chat not found")).when(sender).send(any());
        Task tg = task(NotificationPayload.builder().chatId(1L).broadcastId(8L).build());
        runner.send(tg);
        assertThat(tg.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(tg.getComment()).isEqualTo("chat not found");
        verify(broadcasts).addResults(8L, 0, 1);

        doThrow(new RuntimeException("x".repeat(1500))).when(sender).send(any());
        Task mail = task(NotificationPayload.builder().email("a@x.ru").build());
        runner.send(mail);
        assertThat(mail.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(mail.getComment()).hasSize(1000);
    }

    @Test void persistedNotificationsFilterEachDestinationEvenWithFallbackAddress() throws Exception {
        var env = new MockEnvironment().withProperty("offer.delivery.test-chats", "31")
                .withProperty("offer.delivery.test-emails", "qa@example.test");
        env.setActiveProfiles("offer-test");
        var guard = new DeliveryGuard(env);
        var telegram = mock(TelegramClient.class);
        var mail = mock(EmailService.class);
        var dispatcher = new NotificationSender(telegram, mail, "https://example.test");
        ReflectionTestUtils.setField(dispatcher, "guard", guard);
        runner = new NotificationTaskRunner(queue, saver, json, dispatcher, broadcastService, broadcasts, 7);
        ReflectionTestUtils.setField(runner, "guard", guard);

        var denied = NotificationPayload.builder().chatId(32L).email("qa@example.test")
                .title("t").text("x").broadcastId(21L).build();
        assertThatThrownBy(() -> dispatcher.send(denied)).isInstanceOf(DeliveryGuard.Blocked.class);
        Task wrongChat = task(denied);
        Task wrongEmail = task(NotificationPayload.builder().email("other@example.test")
                .title("t").text("x").broadcastId(21L).build());
        Task allowedChat = task(NotificationPayload.builder().chatId(31L)
                .title("t").text("x").broadcastId(21L).build());
        Task allowedEmail = task(NotificationPayload.builder().email("qa@example.test")
                .title("t").text("x").broadcastId(21L).build());
        when(queue.getByTaskTypeAndStatus(TaskType.NOTIFICATION, TaskStatus.NEW, 7))
                .thenReturn(List.of(wrongChat, allowedChat, wrongEmail, allowedEmail));

        runner.run();
        verify(telegram).sendMessage(eq(31L), anyString(), any(), isNull());
        verify(mail).sendEmail(eq("qa@example.test"), eq("t"), anyString());
        verifyNoMoreInteractions(telegram, mail);
        assertThat(List.of(wrongChat, wrongEmail)).extracting(Task::getStatus).containsOnly(TaskStatus.FAILED);
        assertThat(List.of(allowedChat, allowedEmail)).extracting(Task::getStatus).containsOnly(TaskStatus.DONE);
        verify(broadcasts, times(2)).addResults(21L, 0, 1);
        verify(broadcasts, times(2)).addResults(21L, 1, 0);
    }

    @Test void unknownAckDoesNotCountAsDeliveryOrRequeueInTestMode() throws Exception {
        var env = new MockEnvironment().withProperty("offer.delivery.test-chats", "31");
        env.setActiveProfiles("offer-test");
        ReflectionTestUtils.setField(runner, "guard", new DeliveryGuard(env));
        Task saved = task(NotificationPayload.builder().chatId(31L).broadcastId(12L).build());
        doThrow(new TelegramClient.TelegramException(0, "private details")).when(sender).send(any());
        runner.send(saved);
        assertThat(saved.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(saved.getComment()).doesNotContain("private details");
        verify(sender).send(any());
        verify(broadcasts).addResults(12L, 0, 1);
        verify(broadcasts, never()).addResults(12L, 1, 0);
    }
}
