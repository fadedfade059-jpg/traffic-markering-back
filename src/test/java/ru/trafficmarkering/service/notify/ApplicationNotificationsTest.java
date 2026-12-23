package ru.trafficmarkering.service.notify;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.PlacementKind;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.PaymentModel;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ApplicationNotificationsTest {

    private final UUID campaignId = UUID.fromString("00000000-0000-0000-0000-000000000042");
    private UserNotifier notifier;
    private ApplicationNotifications notifications;
    private User creator;
    private User customer;
    private Campaign campaign;
    private Application application;

    @BeforeEach
    void setUp() {
        notifier = mock(UserNotifier.class);
        notifications = new ApplicationNotifications(notifier, event -> {});
        creator = User.builder().id(2L).name("Аня").build();
        customer = User.builder().id(1L).name("Босс").build();
        campaign = Campaign.builder().id(campaignId).title("Кроссовки").customer(customer).build();
        application = Application.builder().campaign(campaign).creator(creator).build();
    }

    @Test
    @DisplayName("Подача по снимку: рекламодателю пишем про зафиксированные просмотры и надбавки")
    void submittedBySnapshot() {
        campaign.setPaymentModel(PaymentModel.SNAPSHOT);
        notifications.submitted(application);
        verify(notifier).notify(eq(customer), eq("Новый ролик по кампании «Кроссовки»"),
                argThat(body -> body.startsWith("Аня подал работу") && body.contains("надбавки")),
                eq("Посмотреть отклик"), eq("/app/campaigns/" + campaignId));
    }

    @Test
    @DisplayName("Непрерывная оплата: просим одобрить, чтобы пошли просмотры")
    void submittedContinuous() {
        notifications.submitted(application);
        verify(notifier).notify(eq(customer), any(), argThat(body -> body.startsWith("Аня прислал ролик")),
                any(), eq("/app/campaigns/" + campaignId));
    }

    @Test
    @DisplayName("Отказ по надбавке с причиной: причина попадает в текст")
    void placementRejectedWithReason() {
        application.link().setNote("Ссылки нет в шапке");
        notifications.placementRejected(application, PlacementKind.LINK);
        verify(notifier).notify(eq(creator), eq("Надбавка не подтверждена"),
                argThat(body -> body.startsWith("Ссылка в профиле по кампании «Кроссовки» не подтверждена.")
                        && body.contains("\nПричина: Ссылки нет в шапке")),
                eq("Мои работы"), eq("/app/applications"));
    }

    @Test
    @DisplayName("Отказ по промокоду без причины: строки «Причина» нет")
    void placementRejectedWithoutReason() {
        notifications.placementRejected(application, PlacementKind.PROMO);
        verify(notifier).notify(eq(creator), any(),
                argThat(body -> body.startsWith("Промокод в закрепе") && !body.contains("Причина")),
                any(), any());
    }

    @Test
    @DisplayName("Ссылка пропала к концу срока размещения")
    void linkMissing() {
        notifications.linkMissingAtRetentionEnd(application);
        verify(notifier).notify(eq(creator), eq("Ссылки нет в профиле"),
                argThat(body -> body.contains("«Кроссовки»") && body.contains("Проверить снова")),
                eq("Мои работы"), eq("/app/applications"));
    }

    @Test
    @DisplayName("Отклонённый ролик: причина и ссылка на доску")
    void rejectedWithReason() {
        application.setStatus(ApplicationStatus.REJECTED);
        application.setRejectionReason("Не по теме");
        notifications.decided(application);
        verify(notifier).notify(eq(creator), eq("Ролик отклонён"),
                argThat(body -> body.contains("«Кроссовки» не приняли.") && body.contains("Причина: Не по теме")),
                eq("Открыть офферы"), eq("/app/board"));
    }

    @Test
    @DisplayName("Отклонённый ролик без причины")
    void rejectedWithoutReason() {
        application.setStatus(ApplicationStatus.REJECTED);
        notifications.decided(application);
        verify(notifier).notify(eq(creator), eq("Ролик отклонён"), argThat(body -> !body.contains("Причина")),
                any(), any());
    }

    @Test
    void reducedApprovalDisclosesPercentAndReason() {
        application.setStatus(ApplicationStatus.APPROVED);
        application.setPayoutReductionPercent(20);
        application.setPayoutReductionReason("Вставка короче 5 секунд");
        notifications.decided(application);
        verify(notifier).notify(eq(creator), eq("✅ Ролик одобрен"),
                argThat(body -> body.contains("снизили на 20%.\nПричина: Вставка короче 5 секунд")),
                any(), eq("/app/applications"));
    }

    @Test
    @DisplayName("Завершённая работа ведёт в финансы")
    void completed() {
        application.setStatus(ApplicationStatus.COMPLETED);
        notifications.decided(application);
        verify(notifier).notify(eq(creator), eq("Работа завершена"), argThat(body -> body.contains("«Финансы»")),
                eq("Мои финансы"), eq("/app/earnings"));
    }

    @Test
    @DisplayName("Прочие статусы не уведомляют")
    void otherStatusesSilent() {
        application.setStatus(ApplicationStatus.PENDING);
        notifications.decided(application);
        verifyNoInteractions(notifier);
        verify(notifier, never()).notify(any(), any(), any(), any(), any());
    }
}
