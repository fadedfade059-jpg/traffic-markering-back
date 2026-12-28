package ru.trafficmarkering.service.notify;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.notify.BroadcastDTO;
import ru.trafficmarkering.dto.notify.BroadcastPayload;
import ru.trafficmarkering.dto.notify.BroadcastRequestDTO;
import ru.trafficmarkering.dto.notify.NotificationPayload;
import ru.trafficmarkering.dto.notify.ReachDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.notify.Broadcast;
import ru.trafficmarkering.model.notify.BroadcastAudience;
import ru.trafficmarkering.model.notify.BroadcastChannel;
import ru.trafficmarkering.model.notify.BroadcastStatus;
import ru.trafficmarkering.model.studio.StudioProfile;
import ru.trafficmarkering.repository.BroadcastRepository;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.task.TaskAdder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BroadcastServiceTest {

    private BroadcastRepository broadcasts;
    private StudioProfileRepository profiles;
    private CurrentUserService currentUser;
    private TaskAdder tasks;
    private BroadcastService service;
    private final User admin = User.builder().id(9L).username("root@offer.ru").role(Role.SUPER_ADMIN).build();

    @BeforeEach
    void setUp() {
        broadcasts = mock(BroadcastRepository.class);
        profiles = mock(StudioProfileRepository.class);
        currentUser = mock(CurrentUserService.class);
        tasks = mock(TaskAdder.class);
        service = new BroadcastService(broadcasts, profiles, currentUser, tasks);
        when(currentUser.require(Role.SUPER_ADMIN)).thenReturn(admin);
        when(profiles.findById(any())).thenReturn(Optional.empty());
    }

    private static BroadcastRepository.ReachRow reachRow(String role, long total, long tg, long week, long email,
                                                         long both) {
        return new BroadcastRepository.ReachRow() {
            public String getRole() { return role; }
            public long getTotal() { return total; }
            public long getTelegram() { return tg; }
            public long getTelegramWeek() { return week; }
            public long getEmail() { return email; }
            public long getBoth() { return both; }
        };
    }

    private static BroadcastRepository.Recipient recipient(long id, String username, Long telegramId) {
        return new BroadcastRepository.Recipient() {
            public Long getUserId() { return id; }
            public String getUsername() { return username; }
            public String getName() { return "u" + id; }
            public Long getTelegramId() { return telegramId; }
        };
    }

    private static Broadcast queued(BroadcastAudience audience, BroadcastChannel channel) {
        return Broadcast.builder().id(5L).audience(audience).channel(channel).title("Новость").text("Текст")
                .buttonText("Открыть").buttonUrl("/app/board").status(BroadcastStatus.QUEUED)
                .createdAt(Instant.parse("2026-12-01T10:00:00Z")).build();
    }

    @Test
    @DisplayName("emailOf: почта только у обычных учёток с @")
    void emailOf() {
        assertThat(BroadcastService.emailOf(null)).isNull();
        assertThat(BroadcastService.emailOf("tg:12")).isNull();
        assertThat(BroadcastService.emailOf("noemail")).isNull();
        assertThat(BroadcastService.emailOf("a@b.ru")).isEqualTo("a@b.ru");
    }

    @Test
    @DisplayName("Охват: досягаемые = Telegram + почта − у кого есть оба")
    void reachCountsUnion() {
        when(broadcasts.reach()).thenReturn(List.of(reachRow("CREATOR", 100, 40, 5, 70, 20)));

        List<ReachDTO> reach = service.reach();

        assertThat(reach).containsExactly(new ReachDTO("CREATOR", 100, 40, 5, 70, 90));
        verify(currentUser).require(Role.SUPER_ADMIN);
    }

    @Test
    @DisplayName("Список рассылок — последние 50 в виде DTO")
    void listMapsToDto() {
        when(broadcasts.findAllByOrderByCreatedAtDesc(any())).thenReturn(List.of(queued(BroadcastAudience.ALL,
                BroadcastChannel.ANY)));

        List<BroadcastDTO> list = service.list();

        assertThat(list).hasSize(1);
        assertThat(list.get(0).audience()).isEqualTo("ALL");
        assertThat(list.get(0).status()).isEqualTo("QUEUED");
        assertThat(list.get(0).createdAt()).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"));
    }

    @Test
    @DisplayName("Создание: строки обрезаются, пустая кнопка становится null, ставится таска BROADCAST")
    void createQueuesBroadcast() {
        when(broadcasts.save(any(Broadcast.class))).thenAnswer(inv -> {
            Broadcast b = inv.getArgument(0);
            b.setId(77L);
            return b;
        });

        BroadcastDTO dto = service.create(new BroadcastRequestDTO(BroadcastAudience.CREATOR, BroadcastChannel.TELEGRAM,
                "  Заголовок ", " Текст  ", "   ", null, false));

        ArgumentCaptor<Broadcast> saved = ArgumentCaptor.forClass(Broadcast.class);
        verify(broadcasts).save(saved.capture());
        assertThat(saved.getValue().getTitle()).isEqualTo("Заголовок");
        assertThat(saved.getValue().getText()).isEqualTo("Текст");
        assertThat(saved.getValue().getButtonText()).isNull();
        assertThat(saved.getValue().getButtonUrl()).isNull();
        assertThat(saved.getValue().getStatus()).isEqualTo(BroadcastStatus.QUEUED);
        assertThat(saved.getValue().getCreatedBy()).isEqualTo(9L);
        assertThat(dto.id()).isEqualTo(77L);
        ArgumentCaptor<Object> task = ArgumentCaptor.forClass(Object.class);
        verify(tasks).addTask(task.capture());
        assertThat(task.getValue()).isEqualTo(new BroadcastPayload(77L));
    }

    @Test
    @DisplayName("Пробная отправка в Telegram уходит админу и не пишется в историю")
    void testSendToTelegram() {
        StudioProfile profile = new StudioProfile();
        profile.setTelegramId(555L);
        when(profiles.findById(9L)).thenReturn(Optional.of(profile));

        BroadcastDTO dto = service.create(new BroadcastRequestDTO(BroadcastAudience.ALL, BroadcastChannel.ANY,
                "Т", "Б", " Кнопка ", " /app ", true));

        assertThat(dto).isNull();
        verify(broadcasts, never()).save(any());
        ArgumentCaptor<Object> task = ArgumentCaptor.forClass(Object.class);
        verify(tasks).addTask(task.capture());
        NotificationPayload message = (NotificationPayload) task.getValue();
        assertThat(message.getChatId()).isEqualTo(555L);
        assertThat(message.getEmail()).isNull();
        assertThat(message.getButtonText()).isEqualTo("Кнопка");
        assertThat(message.getButtonUrl()).isEqualTo("/app");
        assertThat(message.getBroadcastId()).isNull();
    }

    @Test
    @DisplayName("Пробная отправка на почту без почты — 400 с понятным текстом")
    void testSendWithoutEmail() {
        User tgAdmin = User.builder().id(9L).username("tg:1").role(Role.SUPER_ADMIN).build();
        when(currentUser.require(Role.SUPER_ADMIN)).thenReturn(tgAdmin);

        assertThatThrownBy(() -> service.create(new BroadcastRequestDTO(BroadcastAudience.ALL, BroadcastChannel.EMAIL,
                "Т", "Б", null, null, true)))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).isEqualTo("У вашей учётки нет почты");
                });
        verify(tasks, never()).addTask(any());
    }

    @Test
    @DisplayName("Пробная отправка в Telegram без привязки — 400 с просьбой привязать")
    void testSendWithoutTelegram() {
        assertThatThrownBy(() -> service.create(new BroadcastRequestDTO(BroadcastAudience.ALL,
                BroadcastChannel.TELEGRAM, "Т", "Б", null, null, true)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getReason()).startsWith("Привяжите Telegram"));
    }

    @Test
    @DisplayName("Разложение: по сообщению на досягаемого получателя, статус SENDING")
    void expandCreatesMessages() {
        Broadcast broadcast = queued(BroadcastAudience.CREATOR, BroadcastChannel.ANY);
        when(broadcasts.findById(5L)).thenReturn(Optional.of(broadcast));
        when(broadcasts.recipients(List.of("CREATOR"))).thenReturn(List.of(
                recipient(1, "a@x.ru", 100L),
                recipient(2, "b@x.ru", null),
                recipient(3, "tg:3", null)));

        service.expand(5L);

        ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
        verify(tasks, times(2)).addTask(sent.capture());
        NotificationPayload first = (NotificationPayload) sent.getAllValues().get(0);
        NotificationPayload second = (NotificationPayload) sent.getAllValues().get(1);
        assertThat(first.getChatId()).isEqualTo(100L);
        assertThat(first.getBroadcastId()).isEqualTo(5L);
        assertThat(first.getButtonUrl()).isEqualTo("/app/board");
        assertThat(second.getEmail()).isEqualTo("b@x.ru");
        assertThat(broadcast.getTotal()).isEqualTo(2);
        assertThat(broadcast.getStatus()).isEqualTo(BroadcastStatus.SENDING);
        assertThat(broadcast.getFinishedAt()).isNull();
        verify(broadcasts).save(broadcast);
    }

    @Test
    @DisplayName("Разложение без получателей сразу завершает рассылку")
    void expandWithoutRecipientsFinishes() {
        Broadcast broadcast = queued(BroadcastAudience.ALL, BroadcastChannel.TELEGRAM);
        when(broadcasts.findById(5L)).thenReturn(Optional.of(broadcast));
        when(broadcasts.recipients(any())).thenReturn(List.of(recipient(1, "a@x.ru", null)));

        service.expand(5L);

        verify(tasks, never()).addTask(any());
        assertThat(broadcast.getTotal()).isZero();
        assertThat(broadcast.getStatus()).isEqualTo(BroadcastStatus.DONE);
        assertThat(broadcast.getFinishedAt()).isNotNull();
    }

    @Test
    @DisplayName("Разложение пропускает отсутствующую и уже разложенную рассылку")
    void expandIgnoresMissingOrNotQueued() {
        when(broadcasts.findById(1L)).thenReturn(Optional.empty());
        service.expand(1L);

        Broadcast sending = queued(BroadcastAudience.ALL, BroadcastChannel.ANY);
        sending.setStatus(BroadcastStatus.SENDING);
        when(broadcasts.findById(5L)).thenReturn(Optional.of(sending));
        service.expand(5L);

        verify(broadcasts, never()).recipients(any());
        verify(broadcasts, never()).save(any());
    }

    @Test void persistedBroadcastOnlyEnqueuesExplicitlyAllowedRecipients() {
        var env = new MockEnvironment().withProperty("offer.delivery.test-chats", "31")
                .withProperty("offer.delivery.test-emails", "qa@example.test");
        env.setActiveProfiles("offer-test");
        ReflectionTestUtils.setField(service, "guard", new DeliveryGuard(env));
        Broadcast broadcast = queued(BroadcastAudience.ALL, BroadcastChannel.ANY);
        when(broadcasts.findById(5L)).thenReturn(Optional.of(broadcast));
        when(broadcasts.recipients(any())).thenReturn(List.of(
                recipient(1, "qa@example.test", 32L),
                recipient(2, "other@example.test", null),
                recipient(3, "tg:3", 31L),
                recipient(4, "qa@example.test", null)));

        service.expand(5L);
        ArgumentCaptor<NotificationPayload> sent = ArgumentCaptor.forClass(NotificationPayload.class);
        verify(tasks, times(2)).addTask(sent.capture());
        assertThat(sent.getAllValues().getFirst().getChatId()).isEqualTo(31L);
        assertThat(sent.getAllValues().getLast().getEmail()).isEqualTo("qa@example.test");
        assertThat(broadcast.getTotal()).isEqualTo(4);
        assertThat(broadcast.getFailed()).isEqualTo(2);
        assertThat(broadcast.getSent()).isZero();
        assertThat(broadcast.getStatus()).isEqualTo(BroadcastStatus.SENDING);
    }

    @Test void emptyTestListLeavesNoQueuedDeliveryAndNoFalseSuccessCount() {
        var env = new MockEnvironment();
        env.setActiveProfiles("offer-test");
        ReflectionTestUtils.setField(service, "guard", new DeliveryGuard(env));
        Broadcast broadcast = queued(BroadcastAudience.ALL, BroadcastChannel.ANY);
        when(broadcasts.findById(5L)).thenReturn(Optional.of(broadcast));
        when(broadcasts.recipients(any())).thenReturn(List.of(
                recipient(1, "tg:1", 31L), recipient(2, "qa@example.test", null)));
        service.expand(5L);
        assertThat(broadcast.getFailed()).isEqualTo(2);
        assertThat(broadcast.getSent()).isZero();
        assertThat(broadcast.getFinishedAt()).isNotNull();
        assertThatThrownBy(() -> service.create(new BroadcastRequestDTO(BroadcastAudience.ALL,
                BroadcastChannel.EMAIL, "t", "x", null, null, true)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(tasks, never()).addTask(any());
    }
}
