package ru.trafficmarkering.service.task.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.dto.email.EmailTaskPayload;
import ru.trafficmarkering.model.task.Task;
import ru.trafficmarkering.model.task.TaskStatus;
import ru.trafficmarkering.model.task.TaskType;
import ru.trafficmarkering.repository.GetterTaskByStatus;
import ru.trafficmarkering.repository.SaverTask;
import ru.trafficmarkering.service.email.EmailService;

import java.util.List;

@Component
class EmailTaskRunner extends AbstractRunnableTask {

    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryGuard guard = DeliveryGuard.standard();

    private final GetterTaskByStatus getterTaskByStatus;
    private final EmailService emailService;
    private final ObjectMapper objectMapper;

    EmailTaskRunner(GetterTaskByStatus getterTaskByStatus,
                    EmailService emailService,
                    ObjectMapper objectMapper,
                    SaverTask saverTask) {
        super(saverTask);
        this.getterTaskByStatus = getterTaskByStatus;
        this.emailService = emailService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected List<Task> fetchBatch(int batchSize) {
        if (guard.studioOnly()) return List.of();
        return getterTaskByStatus.getByTaskTypeAndStatus(TaskType.EMAIL, TaskStatus.NEW, batchSize);
    }

    @Override
    protected void process(Task task) throws Exception {
        try {
            EmailTaskPayload payload = objectMapper.readValue(task.getPayload(), EmailTaskPayload.class);
            guard.requireEmail(payload.getTo());
            emailService.sendEmail(payload.getTo(), payload.getSubject(), payload.getHtml());
        } catch (DeliveryGuard.Blocked e) {
            throw e;
        } catch (Exception e) {
            if (guard.restricted()) {
                // AbstractRunnableTask records exception text. Do not persist payloads or service responses.
                throw new IllegalStateException("Доставка тестового письма не подтверждена");
            }
            throw e;
        }
    }
}
