package ru.trafficmarkering.service.campaign.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CampaignProperties;
import ru.trafficmarkering.dto.campaign.CampaignCreateUpdateRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignContentRateDTO;
import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.dto.campaign.CampaignStatusUpdateRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignTransferRequestDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.campaign.CampaignTopic;
import ru.trafficmarkering.repository.CampaignDeleter;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.GetterCampaignTopic;
import ru.trafficmarkering.repository.GetterCustomerProfile;
import ru.trafficmarkering.repository.SaverCampaign;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.application.ApplicationService;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.service.notify.UserNotifier;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.wallet.WalletService;

import java.time.Instant;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CampaignServiceImplTest {

    private final GetterCampaign getterCampaign = mock(GetterCampaign.class);
    private final GetterCampaignTopic getterCampaignTopic = mock(GetterCampaignTopic.class);
    private final SaverCampaign saverCampaign = mock(SaverCampaign.class);
    private final CampaignDeleter campaignDeleter = mock(CampaignDeleter.class);
    private final GetterApplication getterApplication = mock(GetterApplication.class);
    private final GetterCustomerProfile getterCustomerProfile = mock(GetterCustomerProfile.class);
    private final CurrentUserService currentUserService = mock(CurrentUserService.class);
    private final CampaignAccrualService campaignAccrualService = mock(CampaignAccrualService.class);
    private final ApplicationService applicationService = mock(ApplicationService.class);
    private final FileStorage fileStorage = mock(FileStorage.class);
    private final WalletService walletService = mock(WalletService.class);
    private final CampaignProperties campaignProperties = new CampaignProperties();
    private final UserRepository userRepository = mock(UserRepository.class);
    private final UserNotifier userNotifier = mock(UserNotifier.class);

    private final CampaignServiceImpl service = new CampaignServiceImpl(
            getterCampaign, getterCampaignTopic, saverCampaign, campaignDeleter, getterApplication,
            getterCustomerProfile, currentUserService, campaignAccrualService, applicationService, fileStorage, walletService,
            campaignProperties, userRepository, userNotifier);

    private final User customer = User.builder().id(1L).username("brand@traffic.ru").name("Бренд").role(Role.CUSTOMER).build();

    @BeforeEach
    void setUp() {
        when(currentUserService.require()).thenReturn(customer);
        when(getterCustomerProfile.getByUserId(1L)).thenReturn(Optional.empty());
        when(saverCampaign.save(any(Campaign.class))).thenAnswer(inv -> {
            Campaign campaign = inv.getArgument(0);
            if (campaign.getId() == null) {
                campaign.setId(UUID.randomUUID());
            }
            return campaign;
        });
    }

    private Campaign campaign(CampaignStatus status, String title, Instant updatedAt) {
        Campaign campaign = Campaign.builder()
                .id(UUID.randomUUID())
                .customer(customer)
                .title(title)
                .status(status)
                .budgetKopecks(10_000_00L)
                .spentKopecks(0L)
                .build();
        campaign.setUpdatedAt(updatedAt);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForUpdate(campaign.getId())).thenReturn(Optional.of(campaign));
        return campaign;
    }

    private void customerHas(Campaign... campaigns) {
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of(campaigns));
    }

    @Test
    void startDraftOffersLatestUnfinishedDraftInsteadOfCreatingAnother() {
        Campaign older = campaign(CampaignStatus.DRAFT, "Старый", Instant.parse("2026-09-20T10:00:00Z"));
        Campaign latest = campaign(CampaignStatus.DRAFT, "Свежий", Instant.parse("2026-09-24T10:00:00Z"));
        customerHas(older, latest);

        CampaignDTO draft = service.startDraft(false);

        assertThat(draft.id()).isEqualTo(latest.getId());
        verify(saverCampaign, never()).save(any());
        verify(campaignDeleter, never()).deleteById(any());
    }

    @Test
    void startDraftCreatesBlankDraftWhenNoneIsUnfinished() {
        Campaign active = campaign(CampaignStatus.ACTIVE, "Идёт", Instant.now());
        Campaign draftWithApplications = campaign(CampaignStatus.DRAFT, "С откликами", Instant.now());
        when(getterApplication.countByCampaignId(draftWithApplications.getId())).thenReturn(2L);
        customerHas(active, draftWithApplications);

        CampaignDTO draft = service.startDraft(false);

        ArgumentCaptor<Campaign> saved = ArgumentCaptor.forClass(Campaign.class);
        verify(saverCampaign).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(CampaignStatus.DRAFT);
        assertThat(saved.getValue().getTitle()).isNull();
        assertThat(saved.getValue().getPlatforms()).isNotEmpty();
        assertThat(draft.id()).isEqualTo(saved.getValue().getId());
        verify(campaignDeleter, never()).deleteById(any());
    }

    @Test
    void restartDeletesUnfinishedDraftsWithTheirBudgetAndCreatesBlankOne() {
        Campaign first = campaign(CampaignStatus.DRAFT, "Первый", Instant.parse("2026-09-20T10:00:00Z"));
        Campaign second = campaign(CampaignStatus.DRAFT, null, Instant.parse("2026-09-21T10:00:00Z"));
        Campaign active = campaign(CampaignStatus.ACTIVE, "Идёт", Instant.now());
        customerHas(first, second, active);

        CampaignDTO draft = service.startDraft(true);

        verify(walletService).releaseBeforeDelete(first);
        verify(walletService).releaseBeforeDelete(second);
        verify(campaignDeleter).deleteById(first.getId());
        verify(campaignDeleter).deleteById(second.getId());
        verify(campaignDeleter, never()).deleteById(active.getId());
        assertThat(draft.id()).isNotIn(first.getId(), second.getId(), active.getId());
        assertThat(draft.title()).isNull();
    }

    @Test
    void createRefusesSecondUnfinishedDraft() {
        customerHas(campaign(CampaignStatus.DRAFT, "Уже есть", Instant.now()));

        assertThatThrownBy(() -> service.create(CampaignCreateUpdateRequestDTO.builder().title("Ещё один").build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void launchedCampaignCannotGoBackToDraft() {
        Campaign active = campaign(CampaignStatus.ACTIVE, "Идёт", Instant.now());

        assertThatThrownBy(() -> service.updateStatus(active.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.DRAFT).build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(active.getStatus()).isEqualTo(CampaignStatus.ACTIVE);
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void draftCannotLaunchUntilFilled() {
        Campaign draft = campaign(CampaignStatus.DRAFT, "Только название", Instant.now());

        assertThatThrownBy(() -> service.updateStatus(draft.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.ACTIVE).build()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).contains("описание", "обложка", "ставка");
                });
        verify(saverCampaign, never()).save(any());
    }

    private Campaign filledDraft(long budgetKopecks) {
        return filledDraft(budgetKopecks, 1_000_00L);
    }

    private Campaign filledDraft(long budgetKopecks, long minPayoutKopecks) {
        Campaign draft = campaign(CampaignStatus.DRAFT, "Обзор приложения", Instant.now());
        draft.setDescription("Снять короткий ролик");
        draft.setPhotoKey("campaign-photos/cover.png");
        draft.setTopic(CampaignTopic.builder().code("TECH").name("Технологии и гаджеты").build());
        draft.setPlatforms(EnumSet.of(Platform.TIKTOK));
        draft.setRatePerThousandKopecks(350_00L);
        draft.setMinPayoutKopecks(minPayoutKopecks);
        draft.setBudgetKopecks(budgetKopecks);
        return draft;
    }

    @Test
    void launchRefusesBudgetBelowConfiguredMinimum() {
        campaignProperties.setMinBudgetUsd(20_000);
        Campaign draft = filledDraft(19_999_00L);

        assertThatThrownBy(() -> service.updateStatus(draft.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.ACTIVE).build()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).isEqualTo("Минимальный бюджет объявления — 20\u00A0000\u00A0$");
                });
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void launchAcceptsBudgetEqualToConfiguredMinimum() {
        campaignProperties.setMinBudgetUsd(20_000);
        Campaign draft = filledDraft(20_000_00L);

        CampaignDTO launched = service.updateStatus(draft.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.ACTIVE).build());

        assertThat(launched.status()).isEqualTo("ACTIVE");
    }

    @Test
    void launchRefusesPayoutThresholdAboveBudgetShare() {
        Campaign draft = filledDraft(20_000_00L, 2_000_01L);

        assertThatThrownBy(() -> service.updateStatus(draft.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.ACTIVE).build()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).isEqualTo("Порог вывода — не больше 10% бюджета: до 2\u00A0000\u00A0$");
                });
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void launchAcceptsPayoutThresholdEqualToBudgetShare() {
        Campaign draft = filledDraft(20_000_00L, 2_000_00L);

        CampaignDTO launched = service.updateStatus(draft.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.ACTIVE).build());

        assertThat(launched.status()).isEqualTo("ACTIVE");
    }

    @Test
    void launchedCampaignCannotShrinkBudgetBelowPayoutThresholdShare() {
        Campaign active = filledDraft(20_000_00L, 2_000_00L);
        active.setStatus(CampaignStatus.ACTIVE);
        when(getterCampaignTopic.getByCode("TECH")).thenReturn(Optional.of(active.getTopic()));

        assertThatThrownBy(() -> service.update(active.getId(), CampaignCreateUpdateRequestDTO.builder()
                .title(active.getTitle())
                .description(active.getDescription())
                .photoKey(active.getPhotoKey())
                .topic("TECH")
                .platforms(EnumSet.of(Platform.TIKTOK))
                .ratePerThousandKopecks(active.getRatePerThousandKopecks())
                .budgetKopecks(15_000_00L)
                .minPayoutKopecks(2_000_00L)
                .build()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).isEqualTo("Порог вывода — не больше 10% бюджета: до 1\u00A0500\u00A0$");
                });
        verify(saverCampaign, never()).save(any());
    }

    private CampaignCreateUpdateRequestDTO filledRequest(Campaign campaign, long budgetKopecks) {
        when(getterCampaignTopic.getByCode("TECH")).thenReturn(Optional.of(campaign.getTopic()));
        return CampaignCreateUpdateRequestDTO.builder()
                .title(campaign.getTitle())
                .description(campaign.getDescription())
                .photoKey(campaign.getPhotoKey())
                .topic("TECH")
                .platforms(EnumSet.of(Platform.TIKTOK))
                .ratePerThousandKopecks(campaign.getRatePerThousandKopecks())
                .budgetKopecks(budgetKopecks)
                .minPayoutKopecks(campaign.getMinPayoutKopecks())
                .build();
    }

    @Test
    void launchWithZeroBudgetPausesInsteadOfRefusing() {
        campaignProperties.setMinBudgetUsd(20_000);
        Campaign draft = filledDraft(0L);

        CampaignDTO launched = service.updateStatus(draft.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.ACTIVE).build());

        assertThat(launched.status()).isEqualTo("PAUSED");
        assertThat(launched.statusDescription()).isEqualTo("На паузе — ждёт бюджета");
    }

    @Test
    void launchWithZeroBudgetStillRequiresFilledOffer() {
        Campaign draft = filledDraft(0L);
        draft.setDescription(null);

        assertThatThrownBy(() -> service.updateStatus(draft.getId(),
                CampaignStatusUpdateRequestDTO.builder().status(CampaignStatus.ACTIVE).build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getReason()).contains("описание"));
    }

    @Test
    void zeroBudgetOffersAreNotLimitedLikeDrafts() {
        customerHas(filledDraft(0L), campaign(CampaignStatus.DRAFT, "Незаконченный", Instant.now()));
        CampaignCreateUpdateRequestDTO request = filledRequest(filledDraft(0L), 0L);
        request.setStatus(CampaignStatus.ACTIVE);

        CampaignDTO created = service.create(request);

        assertThat(created.status()).isEqualTo("PAUSED");
        verify(walletService).reallocate(any(Campaign.class), eq(0L), eq(0L));
    }

    @Test
    void pausedForLackOfBudgetLaunchesItselfOnceOwnerAllocatesBudget() {
        Campaign waiting = filledDraft(0L);
        waiting.setStatus(CampaignStatus.PAUSED);

        CampaignDTO updated = service.update(waiting.getId(), filledRequest(waiting, 20_000_00L));

        assertThat(updated.status()).isEqualTo("ACTIVE");
        assertThat(updated.statusDescription()).isEqualTo("Активно");
        verify(walletService).reallocate(waiting, 0L, 20_000_00L);
    }

    @Test
    void explicitPauseWinsOverAutoLaunch() {
        Campaign waiting = filledDraft(0L);
        waiting.setStatus(CampaignStatus.PAUSED);
        CampaignCreateUpdateRequestDTO request = filledRequest(waiting, 20_000_00L);
        request.setStatus(CampaignStatus.PAUSED);

        assertThat(service.update(waiting.getId(), request).status()).isEqualTo("PAUSED");
    }

    @Test
    void pausedForLackOfBudgetStillRefusesBudgetBelowMinimum() {
        campaignProperties.setMinBudgetUsd(20_000);
        Campaign waiting = filledDraft(0L);
        waiting.setStatus(CampaignStatus.PAUSED);

        assertThatThrownBy(() -> service.update(waiting.getId(), filledRequest(waiting, 5_000_00L)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getReason()).startsWith("Минимальный бюджет объявления"));
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void pausedWithBudgetStaysPausedWhenBudgetChanges() {
        Campaign paused = filledDraft(20_000_00L);
        paused.setStatus(CampaignStatus.PAUSED);

        CampaignDTO updated = service.update(paused.getId(), filledRequest(paused, 30_000_00L));

        assertThat(updated.status()).isEqualTo("PAUSED");
        assertThat(updated.statusDescription()).isEqualTo("На паузе");
    }

    @Test
    void activeCampaignWithBudgetZeroedGoesOnPause() {
        Campaign active = filledDraft(20_000_00L);
        active.setStatus(CampaignStatus.ACTIVE);

        CampaignDTO updated = service.update(active.getId(), filledRequest(active, 0L));

        assertThat(updated.status()).isEqualTo("PAUSED");
    }

    @Test
    void updateStoresTopicFoundByCode() {
        Campaign draft = campaign(CampaignStatus.DRAFT, "Черновик", Instant.now());
        CampaignTopic cooking = CampaignTopic.builder().code("K7Q2M9XA").name("Кулинария").build();
        when(getterCampaignTopic.getByCode("K7Q2M9XA")).thenReturn(Optional.of(cooking));

        CampaignDTO updated = service.update(draft.getId(),
                CampaignCreateUpdateRequestDTO.builder().title("Черновик").topic(" K7Q2M9XA ").build());

        assertThat(draft.getTopic()).isSameAs(cooking);
        assertThat(updated.topic()).isEqualTo("K7Q2M9XA");
        assertThat(updated.topicDescription()).isEqualTo("Кулинария");
        assertThat(updated.topicAverageRatePerThousandKopecks()).isNull();
    }

    @Test
    void updateRejectsUnknownTopic() {
        Campaign draft = campaign(CampaignStatus.DRAFT, "Черновик", Instant.now());
        when(getterCampaignTopic.getByCode("NOPE")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.update(draft.getId(),
                CampaignCreateUpdateRequestDTO.builder().topic("NOPE").build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void updateStoresSeveralTopicsWithOwnRates() {
        Campaign draft = campaign(CampaignStatus.DRAFT, "Черновик", Instant.now());
        CampaignTopic gaming = CampaignTopic.builder().code("GAMING").name("Игры").build();
        CampaignTopic tech = CampaignTopic.builder().code("TECH").name("Технологии и гаджеты").build();
        when(getterCampaignTopic.getByCode("GAMING")).thenReturn(Optional.of(gaming));
        when(getterCampaignTopic.getByCode("TECH")).thenReturn(Optional.of(tech));

        CampaignDTO updated = service.update(draft.getId(), CampaignCreateUpdateRequestDTO.builder()
                .title("Черновик")
                .contentRates(List.of(
                        new CampaignContentRateDTO("игры", 100_00L, "GAMING"),
                        new CampaignContentRateDTO("Технологии и гаджеты", 250_00L, "TECH")))
                .build());

        assertThat(updated.contentRates()).containsExactly(
                new CampaignContentRateDTO("Игры", 100_00L, "GAMING"),
                new CampaignContentRateDTO("Технологии и гаджеты", 250_00L, "TECH"));
        assertThat(updated.topic()).isEqualTo("GAMING");
        assertThat(updated.ratePerThousandKopecks()).isEqualTo(250_00L);
    }

    private final User superAdmin = User.builder().id(9L).username("boss@traffic.ru").name("Босс").role(Role.SUPER_ADMIN).build();
    private final User creator = User.builder().id(6L).username("blogger@traffic.ru").name("Блогер").role(Role.CREATOR).build();

    /** Черновик, который супер-админ собрал у себя и передаёт заказчику customer */
    private Campaign superAdminDraft() {
        Campaign draft = campaign(CampaignStatus.DRAFT, "Кофе", Instant.now());
        draft.setCustomer(superAdmin);
        draft.setBudgetKopecks(0L);
        superAdminTransfers();
        return draft;
    }

    private void superAdminTransfers() {
        when(currentUserService.require(Role.SUPER_ADMIN)).thenReturn(superAdmin);
        when(userRepository.findById(1L)).thenReturn(Optional.of(customer));
        when(userRepository.findById(6L)).thenReturn(Optional.of(creator));
    }

    private static HttpStatus statusOf(ResponseStatusException e) {
        return (HttpStatus) e.getStatusCode();
    }

    @Test
    void transferMakesRecipientOwnerAndNotifies() {
        Campaign draft = superAdminDraft();

        CampaignDTO dto = service.transfer(draft.getId(), new CampaignTransferRequestDTO(1L));

        assertThat(draft.getCustomer()).isSameAs(customer);
        assertThat(dto.customerId()).isEqualTo(1L);
        // Под FOR UPDATE: иначе параллельный отклик проскочит мимо проверки «нет откликов»
        verify(getterCampaign).getByIdForUpdate(draft.getId());
        verify(getterCampaign, never()).getById(draft.getId());
        verify(userNotifier).notify(eq(customer), anyString(), contains("Кофе"), anyString(),
                eq("/app/campaigns/" + draft.getId()));
    }

    @Test
    void transferReturnsBudgetToOldOwnerAndLaunchesOnRecipientsMoney() {
        campaignProperties.setMinBudgetUsd(20_000);
        Campaign offer = filledDraft(30_000_00L, 2_000_00L);
        offer.setStatus(CampaignStatus.ACTIVE);
        offer.setCustomer(superAdmin);
        superAdminTransfers();
        // Чей кошелёк двигается — смотрим на владельца в момент вызова: сначала прежний, потом новый
        List<User> walletOwners = new ArrayList<>();
        doAnswer(inv -> walletOwners.add(inv.<Campaign>getArgument(0).getCustomer()))
                .when(walletService).reallocate(any(), anyLong(), anyLong());

        CampaignDTO dto = service.transfer(offer.getId(), new CampaignTransferRequestDTO(1L, 20_000_00L));

        verify(walletService).reallocate(offer, 30_000_00L, 0L);
        verify(walletService).reallocate(offer, 0L, 20_000_00L);
        assertThat(walletOwners).containsExactly(superAdmin, customer);
        assertThat(offer.getCustomer()).isSameAs(customer);
        assertThat(offer.getBudgetKopecks()).isEqualTo(20_000_00L);
        assertThat(dto.status()).isEqualTo("ACTIVE");
        verify(userNotifier).notify(eq(customer), anyString(), contains("запущена"), anyString(),
                eq("/app/campaigns/" + offer.getId()));
    }

    @Test
    void transferWithoutBudgetReturnsReservedMoneyAndPauses() {
        Campaign offer = superAdminDraft();
        offer.setStatus(CampaignStatus.ACTIVE);
        offer.setBudgetKopecks(50_000_00L);

        CampaignDTO dto = service.transfer(offer.getId(), new CampaignTransferRequestDTO(1L));

        verify(walletService).reallocate(offer, 50_000_00L, 0L);
        verify(walletService, never()).reallocate(any(), eq(0L), anyLong());
        assertThat(offer.getBudgetKopecks()).isZero();
        assertThat(dto.status()).isEqualTo("PAUSED");
        verify(userNotifier).notify(eq(customer), anyString(), contains("запустится сама"), anyString(),
                eq("/app/campaigns/" + offer.getId()));
    }

    @Test
    void transferWithBudgetRefusedForUnfilledDraft() {
        Campaign draft = superAdminDraft();

        assertThatThrownBy(() -> service.transfer(draft.getId(), new CampaignTransferRequestDTO(1L, 20_000_00L)))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).contains("Не заполнено");
                });
        verifyNoInteractions(walletService);
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void transferWithBudgetRefusedForCompletedCampaign() {
        Campaign offer = superAdminDraft();
        offer.setStatus(CampaignStatus.COMPLETED);

        assertThatThrownBy(() -> service.transfer(offer.getId(), new CampaignTransferRequestDTO(1L, 20_000_00L)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(offer.getCustomer()).isSameAs(superAdmin);
        verifyNoInteractions(walletService);
    }

    @Test
    void transferOfOfferWithoutBudgetTellsRecipientItLaunchesOnceFunded() {
        Campaign offer = superAdminDraft();
        offer.setStatus(CampaignStatus.PAUSED);
        offer.setBudgetKopecks(0L);

        CampaignDTO dto = service.transfer(offer.getId(), new CampaignTransferRequestDTO(1L));

        assertThat(dto.status()).isEqualTo("PAUSED");
        verifyNoInteractions(walletService);
        verify(userNotifier).notify(eq(customer), anyString(), contains("запустится сама"), anyString(),
                eq("/app/campaigns/" + offer.getId()));
    }

    @Test
    void transferOnlyToCustomer() {
        Campaign draft = superAdminDraft();

        assertThatThrownBy(() -> service.transfer(draft.getId(), new CampaignTransferRequestDTO(6L)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(draft.getCustomer()).isSameAs(superAdmin);
        verifyNoInteractions(walletService);
    }

    @Test
    void transferRefusedOnceCreatorsResponded() {
        Campaign draft = superAdminDraft();
        when(getterApplication.countByCampaignId(draft.getId())).thenReturn(2L);

        assertThatThrownBy(() -> service.transfer(draft.getId(), new CampaignTransferRequestDTO(1L)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.CONFLICT));
        assertThat(draft.getCustomer()).isSameAs(superAdmin);
        verifyNoInteractions(walletService);
        verify(saverCampaign, never()).save(any());
    }

    @Test
    void transferToCurrentOwnerRefused() {
        Campaign draft = superAdminDraft();
        draft.setCustomer(customer);

        assertThatThrownBy(() -> service.transfer(draft.getId(), new CampaignTransferRequestDTO(1L)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void transferToUnknownUserIsNotFound() {
        Campaign draft = superAdminDraft();

        assertThatThrownBy(() -> service.transfer(draft.getId(), new CampaignTransferRequestDTO(99L)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void transferForbiddenBelowSuperAdmin() {
        Campaign draft = superAdminDraft();
        when(currentUserService.require(Role.SUPER_ADMIN))
                .thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "Нет доступа"));

        assertThatThrownBy(() -> service.transfer(draft.getId(), new CampaignTransferRequestDTO(1L)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(walletService);
    }
}
