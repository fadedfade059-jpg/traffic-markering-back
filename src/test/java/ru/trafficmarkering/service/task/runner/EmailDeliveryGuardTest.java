package ru.trafficmarkering.service.task.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.dto.email.EmailTaskPayload;
import ru.trafficmarkering.model.task.Task;
import ru.trafficmarkering.model.task.TaskStatus;
import ru.trafficmarkering.model.task.TaskType;
import ru.trafficmarkering.repository.GetterTaskByStatus;
import ru.trafficmarkering.repository.SaverTask;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.email.EmailService;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EmailDeliveryGuardTest {
    private final ObjectMapper json = new ObjectMapper();

    private Task saved(String to) throws Exception {
        return Task.builder().status(TaskStatus.NEW).type(TaskType.EMAIL)
                .payload(json.writeValueAsString(new EmailTaskPayload(to, "QA", "private-body"))).build();
    }

    @Test void privateStudioLeavesSavedMailUntouched() throws Exception {
        var env = new MockEnvironment().withProperty("RAILWAY_ENVIRONMENT_ID", DeliveryGuard.DEVELOPMENT)
                .withProperty("offer.delivery.studio-only", "true")
                .withProperty("offer.delivery.test-emails", "qa@example.test");
        var queue = mock(GetterTaskByStatus.class);
        var mail = mock(EmailService.class);
        var saver = mock(SaverTask.class);
        var runner = new EmailTaskRunner(queue, mail, json, saver);
        ReflectionTestUtils.setField(runner, "batchSize", 3);
        ReflectionTestUtils.setField(runner, "guard", new DeliveryGuard(env));
        var pending = saved("qa@example.test");
        when(queue.getByTaskTypeAndStatus(TaskType.EMAIL, TaskStatus.NEW, 3)).thenReturn(List.of(pending));

        runner.runBatch();

        verifyNoInteractions(queue, saver, mail);
        assertThat(pending.getStatus()).isEqualTo(TaskStatus.NEW);
    }

    @Test void deniedAndUnknownOutcomesNeverBecomeDelivered() throws Exception {
        var env = new MockEnvironment().withProperty("offer.delivery.test-emails", "qa@example.test");
        env.setActiveProfiles("offer-test");
        var mail = mock(EmailService.class);
        var queue = mock(GetterTaskByStatus.class);
        var runner = new EmailTaskRunner(queue, mail, json, mock(SaverTask.class));
        ReflectionTestUtils.setField(runner, "batchSize", 3);
        ReflectionTestUtils.setField(runner, "guard", new DeliveryGuard(env));
        Task denied = saved("other@example.test");
        Task unknown = saved("qa@example.test");
        Task allowed = saved("qa@example.test");
        when(queue.getByTaskTypeAndStatus(TaskType.EMAIL, TaskStatus.NEW, 3))
                .thenReturn(List.of(denied, unknown, allowed));
        doThrow(new IllegalStateException("private-response")).doNothing()
                .when(mail).sendEmail("qa@example.test", "QA", "private-body");

        runner.runBatch();
        verify(mail, times(2)).sendEmail("qa@example.test", "QA", "private-body");
        verifyNoMoreInteractions(mail);
        assertThat(denied.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(unknown.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(unknown.getComment()).doesNotContain("private-response", "private-body");
        assertThat(allowed.getStatus()).isEqualTo(TaskStatus.DONE);
    }
}
