package ru.trafficmarkering.service.campaign.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CampaignProperties;
import ru.trafficmarkering.dto.campaign.CampaignContentRateDTO;
import ru.trafficmarkering.dto.campaign.CampaignCreateUpdateRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.dto.campaign.CampaignMaterialRequestDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignMaterial;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.campaign.MaterialKind;
import ru.trafficmarkering.model.campaign.PaymentModel;
import ru.trafficmarkering.model.profile.CustomerProfile;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Права доступа, удаление, материалы, «ссылка и промокод» и прочие правила сохранения объявления */
class CampaignServiceImplRulesTest {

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
    private final UserRepository userRepository = mock(UserRepository.class);

    private final CampaignServiceImpl service = new CampaignServiceImpl(
            getterCampaign, getterCampaignTopic, saverCampaign, campaignDeleter, getterApplication,
            getterCustomerProfile, currentUserService, campaignAccrualService, applicationService, fileStorage,
            walletService, new CampaignProperties(), userRepository, mock(UserNotifier.class), org.mockito.Mockito.mock(ru.trafficmarkering.brand.BrandBudget.class));

    private final User customer = User.builder().id(1L).username("brand@traffic.ru").name("Бренд").role(Role.CUSTOMER).build();
    private final User admin = User.builder().id(2L).username("admin@traffic.ru").name("Админ").role(Role.ADMIN).build();

    @BeforeEach
    void setUp() {
        when(currentUserService.require()).thenReturn(customer);
        when(getterCustomerProfile.getByUserId(any())).thenReturn(Optional.empty());
        when(saverCampaign.save(any(Campaign.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private Campaign campaign(User owner, CampaignStatus status) {
        Campaign campaign = Campaign.builder()
                .id(UUID.randomUUID())
                .customer(owner)
                .title("Обзор")
                .status(status)
                .budgetKopecks(0L)
                .spentKopecks(0L)
                .build();
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        return campaign;
    }

    private static Consumer<ResponseStatusException> status(HttpStatus status, String reason) {
        return e -> {
            assertThat(e.getStatusCode()).isEqualTo(status);
            assertThat(e.getReason()).isEqualTo(reason);
        };
    }

    private void assertRejected(Runnable call, HttpStatus status, String reason) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, status(status, reason));
    }

    private static CampaignCreateUpdateRequestDTO.CampaignCreateUpdateRequestDTOBuilder draft() {
        return CampaignCreateUpdateRequestDTO.builder().title("Обзор").budgetKopecks(0L);
    }

    @Test
    @DisplayName("Список своих объявлений: отклики считаются все, просмотры — только по одобренным")
    void myCampaignsCountApplicationsAndApprovedViews() {
        Campaign campaign = campaign(customer, CampaignStatus.ACTIVE);
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of(campaign));
        when(getterCustomerProfile.getByUserId(1L)).thenReturn(Optional.of(
                CustomerProfile.builder().company("ООО Бренд").build()));
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(
                Application.builder().status(ApplicationStatus.APPROVED).views(1_000L).build(),
                Application.builder().status(ApplicationStatus.COMPLETED).build(),
                Application.builder().status(ApplicationStatus.PENDING).views(5_000L).build()));

        List<CampaignDTO> campaigns = service.getMyCampaigns();

        assertThat(campaigns).hasSize(1);
        assertThat(campaigns.get(0).applicationsCount()).isEqualTo(3);
        assertThat(campaigns.get(0).totalViews()).isEqualTo(1_000L);
        assertThat(campaigns.get(0).customerCompany()).isEqualTo("ООО Бренд");
    }

    @Test
    @DisplayName("Чужое объявление — 403, несуществующее — 404; админ видит чужие")
    void accessRules() {
        User stranger = User.builder().id(5L).role(Role.CUSTOMER).build();
        Campaign foreign = campaign(stranger, CampaignStatus.ACTIVE);
        Campaign orphan = campaign(null, CampaignStatus.ACTIVE);
        UUID missing = UUID.randomUUID();
        when(getterCampaign.getById(missing)).thenReturn(Optional.empty());

        assertRejected(() -> service.getById(foreign.getId()), HttpStatus.FORBIDDEN, "Это чужое объявление");
        assertRejected(() -> service.getById(orphan.getId()), HttpStatus.FORBIDDEN, "Это чужое объявление");
        assertRejected(() -> service.getById(missing), HttpStatus.NOT_FOUND, "Объявление не найдено: " + missing);

        when(currentUserService.require()).thenReturn(admin);
        assertThat(service.getById(foreign.getId()).id()).isEqualTo(foreign.getId());
        assertThat(service.getById(orphan.getId()).customerId()).isNull();
        assertRejected(() -> service.getById(missing), HttpStatus.NOT_FOUND, "Объявление не найдено: " + missing);
    }

    @Test
    @DisplayName("Отклики объявления: админу без проверки владельца, заказчику — только свои")
    void applicationsOwnerCheck() {
        UUID id = UUID.randomUUID();
        service.getApplications(id);
        verify(applicationService).getByCampaignId(id, 1L);

        when(currentUserService.require()).thenReturn(admin);
        service.getApplications(id);
        verify(applicationService).getByCampaignId(id, null);
    }

    @Test
    @DisplayName("Удаление: с откликами — 409, без — бюджет возвращается в кошелёк и объявление удаляется")
    void deleteRules() {
        Campaign withApplications = campaign(customer, CampaignStatus.ACTIVE);
        when(getterApplication.countByCampaignId(withApplications.getId())).thenReturn(1L);
        assertThatThrownBy(() -> service.delete(withApplications.getId()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(campaignDeleter, never()).deleteById(any());

        Campaign empty = campaign(customer, CampaignStatus.DRAFT);
        service.delete(empty.getId());
        verify(walletService).releaseBeforeDelete(empty);
        verify(campaignDeleter).deleteById(empty.getId());
    }

    @Test
    @DisplayName("Создание черновика с материалами: файл из загрузки и ссылка, названия по умолчанию")
    void createWithMaterials() {
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of());

        service.create(draft().materials(List.of(
                CampaignMaterialRequestDTO.builder().kind(MaterialKind.FILE)
                        .fileKey(" campaign-materials/brief.pdf ").contentType(" application/pdf ").sizeBytes(10L).build(),
                CampaignMaterialRequestDTO.builder().kind(MaterialKind.FILE).title(" Бриф ")
                        .fileKey("campaign-materials/x.pdf").build(),
                CampaignMaterialRequestDTO.builder().kind(MaterialKind.LINK).url(" https://brand.ru/guide ").build(),
                CampaignMaterialRequestDTO.builder().kind(MaterialKind.LINK).title("Сайт").url("http://brand.ru").build()))
                .build());

        org.mockito.ArgumentCaptor<Campaign> saved = org.mockito.ArgumentCaptor.forClass(Campaign.class);
        verify(saverCampaign).save(saved.capture());
        List<CampaignMaterial> materials = saved.getValue().getMaterials();
        assertThat(materials).extracting(CampaignMaterial::getTitle).containsExactly("brief.pdf", "Бриф",
                "https://brand.ru/guide", "Сайт");
        assertThat(materials.get(0).getFileKey()).isEqualTo("campaign-materials/brief.pdf");
        assertThat(materials.get(0).getContentType()).isEqualTo("application/pdf");
        assertThat(materials.get(0).getSizeBytes()).isEqualTo(10L);
        assertThat(materials.get(2).getUrl()).isEqualTo("https://brand.ru/guide");
        verify(walletService).reallocate(saved.getValue(), 0L, 0L);
    }

    @Test
    @DisplayName("Материалы: чужой ключ файла, обход каталога и ссылка без http — 400")
    void badMaterialsRejected() {
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of());

        assertRejected(() -> service.create(draft().materials(List.of(CampaignMaterialRequestDTO.builder()
                        .kind(MaterialKind.FILE).fileKey("avatars/x.png").build())).build()),
                HttpStatus.BAD_REQUEST, "Ключ файла не из загрузки материалов: avatars/x.png");
        assertRejected(() -> service.create(draft().materials(List.of(CampaignMaterialRequestDTO.builder()
                        .kind(MaterialKind.FILE).build())).build()),
                HttpStatus.BAD_REQUEST, "Ключ файла не из загрузки материалов: ");
        assertRejected(() -> service.create(draft().materials(List.of(CampaignMaterialRequestDTO.builder()
                        .kind(MaterialKind.FILE).fileKey("campaign-materials/../secret").build())).build()),
                HttpStatus.BAD_REQUEST, "Ключ файла не из загрузки материалов: campaign-materials/../secret");
        assertRejected(() -> service.create(draft().materials(List.of(CampaignMaterialRequestDTO.builder()
                        .kind(MaterialKind.LINK).url("ftp://brand.ru").build())).build()),
                HttpStatus.BAD_REQUEST, "Ссылка на материал должна начинаться с http:// или https://");
        assertRejected(() -> service.create(draft().materials(List.of(CampaignMaterialRequestDTO.builder()
                        .kind(MaterialKind.LINK).build())).build()),
                HttpStatus.BAD_REQUEST, "Ссылка на материал должна начинаться с http:// или https://");
        verify(saverCampaign, never()).save(any());
    }

    @Test
    @DisplayName("Обложка не из загрузки объявлений, Telegram в площадках, конец раньше начала — 400")
    void otherFieldValidation() {
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of());

        assertRejected(() -> service.create(draft().photoKey("avatars/me.png").build()),
                HttpStatus.BAD_REQUEST, "Ключ фотографии не из загрузки объявлений: avatars/me.png");
        assertRejected(() -> service.create(draft().photoKey("campaign-photos/../x").build()),
                HttpStatus.BAD_REQUEST, "Ключ фотографии не из загрузки объявлений: campaign-photos/../x");
        assertRejected(() -> service.create(draft().platforms(EnumSet.of(Platform.TIKTOK, Platform.TELEGRAM)).build()),
                HttpStatus.BAD_REQUEST, "Площадка не принимает ролики: Telegram");
        assertRejected(() -> service.create(draft().startsAt(Instant.parse("2026-12-10T00:00:00Z"))
                        .endsAt(Instant.parse("2026-12-09T00:00:00Z")).build()),
                HttpStatus.BAD_REQUEST, "Окончание действия объявления раньше его начала");
        assertRejected(() -> service.create(draft().contentRates(List.of(
                        new CampaignContentRateDTO("Игры", 100L, null),
                        new CampaignContentRateDTO("  игры ", 200L, null))).build()),
                HttpStatus.BAD_REQUEST, "Тематика указана дважды: игры");
    }

    @Test
    @DisplayName("Бюджет нельзя опустить ниже уже начисленного")
    void budgetCoversSpent() {
        Campaign campaign = campaign(customer, CampaignStatus.PAUSED);
        campaign.setBudgetKopecks(10_000_00L);
        campaign.setSpentKopecks(3_000_00L);

        assertRejected(() -> service.update(campaign.getId(), draft().budgetKopecks(2_999_99L).build()),
                HttpStatus.BAD_REQUEST, "Бюджет нельзя опустить ниже уже начисленного креаторам: 3 000 $");
        assertRejected(() -> service.update(campaign.getId(), draft().budgetKopecks(null).build()),
                HttpStatus.BAD_REQUEST, "Бюджет нельзя опустить ниже уже начисленного креаторам: 3 000 $");
    }

    @Test
    @DisplayName("«Ссылка и промокод»: ссылка и код проверяются даже в черновике, условия сохраняются")
    void snapshotTermsValidatedAndSaved() {
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of());

        assertRejected(() -> service.create(draft().paymentModel(PaymentModel.SNAPSHOT).promoUrl("http://brand.ru").build()),
                HttpStatus.BAD_REQUEST, "Рекламная ссылка должна начинаться с https://");
        assertRejected(() -> service.create(draft().paymentModel(PaymentModel.SNAPSHOT).promoCode("с пробелом").build()),
                HttpStatus.BAD_REQUEST,
                "Промокод — от 2 до 64 букв и цифр, можно дефис и подчёркивание, без пробелов");

        CampaignDTO dto = service.create(draft().paymentModel(PaymentModel.SNAPSHOT)
                .promoUrl(" https://brand.ru/app ").promoCode(" SALE10 ").promoBenefit(" −10% ")
                .linkBonusPerThousandKopecks(50_00L).promoBonusPerThousandKopecks(30_00L)
                .placementRetentionDays(14).maxRewardPerVideoKopecks(5_000_00L).build());

        assertThat(dto.paymentModel()).isEqualTo("SNAPSHOT");
        assertThat(dto.promoUrl()).isEqualTo("https://brand.ru/app");
        assertThat(dto.promoCode()).isEqualTo("SALE10");
        assertThat(dto.promoBenefit()).isEqualTo("−10%");
        assertThat(dto.linkBonusPerThousandKopecks()).isEqualTo(50_00L);
        assertThat(dto.promoBonusPerThousandKopecks()).isEqualTo(30_00L);
        assertThat(dto.maxRewardPerVideoKopecks()).isEqualTo(5_000_00L);
    }

    @Test
    @DisplayName("Переход на обычную оплату стирает условия «ссылки и промокода»")
    void continuousClearsSnapshotTerms() {
        Campaign campaign = campaign(customer, CampaignStatus.DRAFT);
        campaign.setPaymentModel(PaymentModel.SNAPSHOT);
        campaign.setPromoUrl("https://brand.ru");
        campaign.setPromoCode("SALE");

        CampaignDTO dto = service.update(campaign.getId(), draft().paymentModel(PaymentModel.CONTINUOUS)
                .promoUrl("https://brand.ru").promoCode("SALE").build());

        assertThat(dto.paymentModel()).isEqualTo("CONTINUOUS");
        assertThat(campaign.getPromoUrl()).isNull();
        assertThat(campaign.getPromoCode()).isNull();
    }

    @Test
    @DisplayName("После откликов способ оплаты, ссылку и промокод не поменять; ставки — можно")
    void promoTermsLockedOnceTaken() {
        // Черновик, чтобы проверка заполненности не мешала: правило про отклики одинаково для любого статуса
        Campaign snapshot = campaign(customer, CampaignStatus.DRAFT);
        snapshot.setPaymentModel(PaymentModel.SNAPSHOT);
        snapshot.setPromoUrl("https://brand.ru/app");
        snapshot.setPromoCode("SALE10");
        when(getterApplication.countByCampaignId(snapshot.getId())).thenReturn(2L);

        assertThatThrownBy(() -> service.update(snapshot.getId(), draft().paymentModel(PaymentModel.CONTINUOUS).build()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getReason()).contains("способ оплаты не поменять");
                });
        assertThatThrownBy(() -> service.update(snapshot.getId(), draft()
                .promoUrl("https://brand.ru/other").promoCode("SALE10").build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getReason()).startsWith("Оффер уже взяли креаторы"));
        assertThatThrownBy(() -> service.update(snapshot.getId(), draft()
                .promoUrl("https://brand.ru/app").promoCode("SALE11").build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        CampaignDTO kept = service.update(snapshot.getId(), draft().promoUrl(" https://brand.ru/app ")
                .promoCode("SALE10").linkBonusPerThousandKopecks(70_00L).build());
        assertThat(kept.linkBonusPerThousandKopecks()).isEqualTo(70_00L);
        verify(campaignAccrualService).recalculate(snapshot);

        Campaign continuous = campaign(customer, CampaignStatus.DRAFT);
        when(getterApplication.countByCampaignId(continuous.getId())).thenReturn(1L);
        assertThat(service.update(continuous.getId(), draft().title("Новое название").build()).title())
                .isEqualTo("Новое название");
    }

    @Test
    @DisplayName("Потолок оплачиваемых просмотров меньше порога оплаты — 400, равный или больше — сохраняется")
    void maxPaidViewsNotBelowMin() {
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of());

        assertRejected(() -> service.create(draft().minPaidViews(5_000L).maxPaidViews(4_999L).build()),
                HttpStatus.BAD_REQUEST, "Потолок оплачиваемых просмотров меньше порога оплаты");

        CampaignDTO equal = service.create(draft().minPaidViews(5_000L).maxPaidViews(5_000L).build());
        assertThat(equal.minPaidViews()).isEqualTo(5_000L);
        assertThat(equal.maxPaidViews()).isEqualTo(5_000L);

        CampaignDTO withoutMin = service.create(draft().maxPaidViews(100L).build());
        assertThat(withoutMin.maxPaidViews()).isEqualTo(100L);
    }

    @Test
    @DisplayName("После откликов потолок просмотров можно только поднять или снять")
    void maxPaidViewsOnlyRaisedOnceTaken() {
        String reason = "По объявлению уже есть отклики — потолок оплачиваемых просмотров можно только поднять или снять";
        Campaign capped = campaign(customer, CampaignStatus.DRAFT);
        capped.setMaxPaidViews(10_000L);
        when(getterApplication.countByCampaignId(capped.getId())).thenReturn(1L);

        assertRejected(() -> service.update(capped.getId(), draft().maxPaidViews(9_999L).build()),
                HttpStatus.CONFLICT, reason);
        assertThat(capped.getMaxPaidViews()).isEqualTo(10_000L);

        assertThat(service.update(capped.getId(), draft().maxPaidViews(10_000L).build()).maxPaidViews())
                .isEqualTo(10_000L);
        assertThat(service.update(capped.getId(), draft().maxPaidViews(20_000L).build()).maxPaidViews())
                .isEqualTo(20_000L);
        assertThat(service.update(capped.getId(), draft().build()).maxPaidViews()).isNull();

        // Без потолка поставить его после откликов — тоже срезать задним числом
        Campaign uncapped = campaign(customer, CampaignStatus.DRAFT);
        when(getterApplication.countByCampaignId(uncapped.getId())).thenReturn(3L);
        assertRejected(() -> service.update(uncapped.getId(), draft().maxPaidViews(1_000_000L).build()),
                HttpStatus.CONFLICT, reason);

        // До первого отклика потолок меняется свободно
        Campaign fresh = campaign(customer, CampaignStatus.DRAFT);
        fresh.setMaxPaidViews(10_000L);
        when(getterApplication.countByCampaignId(fresh.getId())).thenReturn(0L);
        assertThat(service.update(fresh.getId(), draft().maxPaidViews(1_000L).build()).maxPaidViews())
                .isEqualTo(1_000L);
    }
}
