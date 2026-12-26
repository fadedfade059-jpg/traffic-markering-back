package ru.trafficmarkering.service.campaign.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.brand.BrandBilling;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.service.fraud.CreatorTrustService;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.PlacementState;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.PaymentModel;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.SaverApplication;
import ru.trafficmarkering.repository.SaverCampaign;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CampaignAccrualServiceImplTest {

    private final GetterApplication getterApplication = mock(GetterApplication.class);
    private final SaverApplication saverApplication = mock(SaverApplication.class);
    private final SaverCampaign saverCampaign = mock(SaverCampaign.class);
    private final CreatorTrustService creatorTrustService = mock(CreatorTrustService.class);
    private final FraudProperties fraudProperties = new FraudProperties();
    private final GetterCampaign getterCampaign = mock(GetterCampaign.class);
    private final BrandBilling brandBilling = mock(BrandBilling.class);

    private final CampaignAccrualService service =
            new CampaignAccrualServiceImpl(getterApplication, saverApplication, saverCampaign,
                    creatorTrustService, fraudProperties, getterCampaign, brandBilling);

    private final User creator = User.builder().id(7L).name("Креатор").role(Role.CREATOR).build();

    @BeforeEach
    void setUp() {
        // По умолчанию креатор проверенный: лимит для ограниченного креатора проверяется отдельными тестами
        when(creatorTrustService.levelsOf(any())).thenReturn(Map.of(creator.getId(), TrustLevel.TRUSTED));
    }

    @Test
    void previewApproval_preservesApprovedReservesAndDoesNotMutateBalances() {
        Campaign campaign = campaign(100, 500);
        campaign.setSpentKopecks(500L);
        Application first = application(ApplicationStatus.COMPLETED, 2_000, 200);
        Application pending = application(ApplicationStatus.PENDING, 4_000, 0);
        pending.setCampaign(campaign);
        Application last = application(ApplicationStatus.APPROVED, 3_000, 300);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(first, pending, last));

        assertEquals(0L, service.previewApproval(pending));
        assertEquals(0L, pending.accrued());
        assertEquals(ApplicationStatus.PENDING, pending.getStatus());
        assertEquals(300L, last.accrued());
        assertEquals(500L, campaign.getSpentKopecks().longValue());
        verify(saverApplication, never()).save(any());
        verify(saverCampaign, never()).save(any());

        pending.setStatus(ApplicationStatus.APPROVED);
        service.recalculate(campaign);
        assertEquals(0L, pending.accrued());
        assertEquals(300L, last.accrued());
    }

    @Test
    void previewApproval_appliesTopicRateTrustThresholdAndFraudRules() {
        Campaign campaign = campaign(500, 10_000);
        campaign.setMinPaidViews(1_000L);
        fraudProperties.setNewCreatorMaxPayableViews(2_000L);
        when(creatorTrustService.levelsOf(any())).thenReturn(Map.of());
        Application pending = application(ApplicationStatus.PENDING, 999, 0);
        pending.setCampaign(campaign);
        pending.setBaseRateKopecks(60L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(pending));

        assertEquals(0L, service.previewApproval(pending));
        pending.setViews(30_000L);
        assertEquals(1_800L, service.previewApproval(pending));
        when(creatorTrustService.levelsOf(any())).thenReturn(Map.of(creator.getId(), TrustLevel.RESTRICTED));
        assertEquals(120L, service.previewApproval(pending));
        pending.setFraudStatus(FraudStatus.FRAUD);
        assertEquals(0L, service.previewApproval(pending));
    }

    @Test
    void previewApproval_snapshotUsesFrozenViewsBonusesAndCaps() {
        Campaign campaign = snapshotCampaign(100_000_00);
        campaign.setMaxPaidViews(4_000L);
        campaign.setMaxRewardPerVideoKopecks(300_00L);
        Application pending = snapshotWork(ApplicationStatus.PENDING, 3_000);
        pending.setCampaign(campaign);
        pending.setViews(50_000L);
        pending.link().setState(PlacementState.PENDING);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(pending));

        assertEquals(240_00L, service.previewApproval(pending));
        pending.setBillingViews(10_000L);
        assertEquals(300_00L, service.previewApproval(pending));
        pending.link().setState(PlacementState.REJECTED);
        assertEquals(200_00L, service.previewApproval(pending));
    }

    @Test
    void recalculate_reducesAvailableAmountOnceAndReleasesRemainingBudget() {
        Campaign campaign = campaign(100, 301);
        Application first = application(ApplicationStatus.APPROVED, 1_000, 100);
        Application reduced = application(ApplicationStatus.APPROVED, 5_000, 0);
        reduced.setPayoutReductionPercent(25);
        Application next = application(ApplicationStatus.PENDING, 1_000, 0);
        next.setCampaign(campaign);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(first, reduced, next));

        assertEquals(51L, service.previewApproval(next));
        next.setStatus(ApplicationStatus.APPROVED);
        service.recalculate(campaign);
        service.recalculate(campaign);

        assertEquals(150L, reduced.accrued());
        assertEquals(51L, next.accrued());
        assertEquals(301L, campaign.getSpentKopecks().longValue());
        assertEquals(5_000L, reduced.totalViews());
    }

    @Test
    void earlierApprovalRespectsAlreadyPaidMoneyAndNeverReducesTheReleasedBudgetTwice() {
        Campaign campaign = campaign(100, 101);
        Application early = application(ApplicationStatus.PENDING, 2_000, 0);
        early.setCampaign(campaign);
        Application late = application(ApplicationStatus.APPROVED, 2_000, 50);
        late.setCreditedKopecks(50L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(early, late));

        assertEquals(51L, service.previewApproval(early));
        early.setStatus(ApplicationStatus.APPROVED);
        early.setPayoutReductionPercent(25);
        service.recalculate(campaign);
        assertEquals(50L, early.getPayoutReductionPriorCreditsKopecks().longValue());
        assertEquals(38L, early.accrued());
        assertEquals(63L, late.accrued());

        // После выплаты высвободившихся 13 центов база уже согласованного снижения остаётся прежней.
        late.setCreditedKopecks(63L);
        service.recalculate(campaign);
        service.recalculate(campaign);
        assertEquals(38L, early.accrued());
        assertEquals(63L, late.accrued());
        assertEquals(101L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void legacyReductionKeepsOriginalBaseAndReleasedCreditsCannotBeSpentAgain() {
        Campaign campaign = campaign(100, 101);
        Application early = application(ApplicationStatus.APPROVED, 2_000, 50);
        early.setPayoutReductionPercent(50);
        early.setPayoutReductionPriorCreditsKopecks(0L);
        Application late = application(ApplicationStatus.APPROVED, 2_000, 51);
        late.setCreditedKopecks(51L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(early, late));

        service.recalculate(campaign);
        assertEquals(50L, early.accrued());
        early.setCreditedKopecks(50L);
        early.setViews(0L);
        early.setFraudStatus(FraudStatus.FRAUD);
        service.recalculate(campaign);
        assertEquals(50L, early.accrued());
        assertEquals(51L, late.accrued());
        assertEquals(101L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void creditReconciliationLoadsTrustOnceAndDoesNotMixBudgets() {
        Campaign first = campaign(100, 101);
        Campaign second = campaign(100, 80);
        Application early = application(ApplicationStatus.APPROVED, 1_000, 100);
        early.setCampaign(first);
        Application late = application(ApplicationStatus.APPROVED, 1_000, 1);
        late.setCampaign(first);
        late.setCreditedKopecks(70L);
        Application rejected = application(ApplicationStatus.REJECTED, 1_000, 0);
        rejected.setCampaign(second);
        rejected.setCreditedKopecks(80L);
        Application another = application(ApplicationStatus.APPROVED, 1_000, 80);
        another.setCampaign(second);
        when(getterApplication.getForCreditReconciliation()).thenReturn(List.of(early, late, rejected, another));

        service.reconcilePriorCredits();

        assertEquals(31L, early.accrued());
        assertEquals(70L, late.accrued());
        assertEquals(80L, rejected.accrued());
        assertEquals(0L, another.accrued());
        assertEquals(101L, first.getSpentKopecks().longValue());
        assertEquals(80L, second.getSpentKopecks().longValue());
        verify(creatorTrustService).levelsOf(any());
        verify(getterApplication, never()).getByCampaignIdOrderByCreatedAt(any());
    }

    @Test
    void reducedSnapshotKeepsReservedBonusAfterOtherCreditsAndReleasesItOnRejection() {
        Campaign campaign = snapshotCampaign(800_00L);
        Application early = snapshotWork(ApplicationStatus.PENDING, 10_000);
        early.setCampaign(campaign);
        early.link().setState(PlacementState.PENDING);
        Application late = snapshotWork(ApplicationStatus.APPROVED, 20_000);
        late.setCreditedKopecks(200_00L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(early, late));

        assertEquals(600_00L, service.previewApproval(early));
        early.setStatus(ApplicationStatus.APPROVED);
        early.setPayoutReductionPercent(20);
        service.recalculate(campaign);
        assertEquals(480_00L, early.accrued());
        assertEquals(320_00L, late.accrued());
        late.setCreditedKopecks(320_00L);
        early.setCreditedKopecks(400_00L);
        service.recalculate(campaign);
        assertEquals(480_00L, early.accrued());
        early.link().setState(PlacementState.REJECTED);
        service.recalculate(campaign);
        assertEquals(400_00L, early.accrued());
        assertEquals(400_00L, late.accrued());
        assertEquals(800_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void recalculate_snapshotReductionSurvivesBonusChangesAndVideoCap() {
        Campaign campaign = snapshotCampaign(10_000_00);
        campaign.setMaxRewardPerVideoKopecks(700_00L);
        Application work = snapshotWork(ApplicationStatus.APPROVED, 10_000);
        work.setPayoutReductionPercent(20);
        work.link().setState(PlacementState.PENDING);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(work));

        service.recalculate(campaign);
        assertEquals(560_00L, work.accrued());
        work.link().setState(PlacementState.REJECTED);
        service.recalculate(campaign);
        assertEquals(400_00L, work.accrued());
        assertEquals(400_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void releasedUnpaidReserveCanFundAnEarlierReducedAward() {
        Campaign campaign = campaign(100, 100);
        Application early = application(ApplicationStatus.APPROVED, 1_000, 0);
        early.setPayoutReductionPercent(25);
        Application later = application(ApplicationStatus.APPROVED, 800, 80);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(early, later));
        service.recalculate(campaign);
        assertEquals(15L, early.accrued());
        later.setStatus(ApplicationStatus.REJECTED);
        service.recalculate(campaign);
        service.recalculate(campaign);
        assertEquals(75L, early.accrued());
        assertEquals(0L, later.accrued());
    }

    @Test
    void automatedFlagDoesNotKeepARejectedBonus() {
        Campaign campaign = snapshotCampaign(100_000);
        Application work = snapshotWork(ApplicationStatus.APPROVED, 10_000);
        work.freezeTerms(campaign);
        work.link().setState(PlacementState.PENDING);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(work));
        service.recalculate(campaign);
        work.setFraudStatus(FraudStatus.FRAUD);
        service.recalculate(campaign);
        assertEquals(80_000L, work.accrued());
        work.link().setState(PlacementState.REJECTED);
        service.recalculate(campaign);
        assertEquals(50_000L, work.accrued());
    }

    @Test
    void legacyFloorProtectsExistingReservationButNotAfterViewCorrection() {
        Campaign campaign = campaign(100, 10_000);
        Application work = application(ApplicationStatus.APPROVED, 10_000, 1_000);
        work.setTermsSource("LEGACY");
        work.setTermsMinViews(12_000L);
        work.setLegacyReservedViews(10_000L);
        work.setLegacyReservedKopecks(1_000L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(work));
        service.recalculate(campaign);
        assertEquals(1_000L, work.accrued());
        work.setViews(5_000L);
        service.recalculate(campaign);
        assertEquals(0L, work.accrued());
        work.setViews(10_000L);
        service.recalculate(campaign);
        assertEquals(0L, work.accrued());
    }

    @Test
    void recalculate_zeroesConfirmedFraud() {
        // Накрутка распознана: заказчик за ботов не платит, бюджет освобождается для следующих
        Campaign campaign = campaign(350_00, 1_000_00);
        Application fraud = application(ApplicationStatus.APPROVED, 2_000, 700_00);
        fraud.setFraudStatus(FraudStatus.FRAUD);
        fraud.setFraudReviewedAt(java.time.Instant.now());
        Application honest = application(ApplicationStatus.APPROVED, 2_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(fraud, honest));

        service.recalculate(campaign);

        assertEquals(0L, fraud.getAccruedKopecks().longValue());
        assertEquals(700_00L, honest.getAccruedKopecks().longValue());
        assertEquals(700_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void recalculate_paysEachVideoByItsContentTopicRate() {
        // Ставка тематики зафиксирована при подаче: смена общей ставки объявления её не трогает
        Campaign campaign = campaign(115_00, 100_000_00);
        Application games = application(ApplicationStatus.APPROVED, 10_000, 0);
        games.setContentTopic("CS и Dota 2");
        games.setBaseRateKopecks(115_00L);
        Application humor = application(ApplicationStatus.APPROVED, 10_000, 0);
        humor.setContentTopic("Юмор");
        humor.setBaseRateKopecks(15_00L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(games, humor));

        campaign.setRatePerThousandKopecks(200_00L);
        service.recalculate(campaign);

        assertEquals(1_150_00L, games.getAccruedKopecks().longValue());
        assertEquals(150_00L, humor.getAccruedKopecks().longValue());
    }

    @Test
    void recalculate_suspiciousStillAccruesButFrozenLater() {
        // Подозрение — не приговор: начисление считается, замораживается только зачисление в кошелёк
        Campaign campaign = campaign(350_00, 100_000_00);
        Application suspicious = application(ApplicationStatus.APPROVED, 2_000, 0);
        suspicious.setFraudStatus(FraudStatus.SUSPICIOUS);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(suspicious));

        service.recalculate(campaign);

        assertEquals(700_00L, suspicious.getAccruedKopecks().longValue());
    }

    @Test
    void recalculateById_usesFreshlyLoadedCampaign() {
        Campaign campaign = campaign(350_00, 1_000_00);
        Application honest = application(ApplicationStatus.APPROVED, 2_000, 0);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(honest));

        service.recalculate(campaign.getId());

        assertEquals(700_00L, campaign.getSpentKopecks().longValue());
        verify(saverCampaign).save(campaign);
    }

    @Test
    void recalculateById_ignoresDeletedCampaign() {
        UUID deleted = UUID.randomUUID();
        when(getterCampaign.getById(deleted)).thenReturn(Optional.empty());

        service.recalculate(deleted);

        verify(saverCampaign, never()).save(any());
    }

    @Test
    void recalculate_capsOnlyRestrictedCreatorPayableViews() {
        fraudProperties.setNewCreatorMaxPayableViews(10_000L);
        when(creatorTrustService.levelsOf(any())).thenReturn(Map.of(creator.getId(), TrustLevel.NEW));
        Campaign campaign = campaign(100_00, 100_000_00);
        Application viral = application(ApplicationStatus.APPROVED, 250_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(viral));

        service.recalculate(campaign);

        assertEquals(25_000_00L, viral.getAccruedKopecks().longValue());

        when(creatorTrustService.levelsOf(any())).thenReturn(Map.of(creator.getId(), TrustLevel.RESTRICTED));
        service.recalculate(campaign);
        assertEquals(1_000_00L, viral.getAccruedKopecks().longValue());

        when(creatorTrustService.levelsOf(any())).thenReturn(Map.of(creator.getId(), TrustLevel.TRUSTED));
        service.recalculate(campaign);

        assertEquals(25_000_00L, viral.getAccruedKopecks().longValue());
    }

    @Test
    void recalculate_cutsLastAccrualByRemainingBudget() {
        // Бюджет 1 000 $, ставка 350 $ за тысячу: первому хватает целиком, второму — только остаток
        Campaign campaign = campaign(350_00, 1_000_00);
        Application first = application(ApplicationStatus.APPROVED, 2_000, 0);
        Application second = application(ApplicationStatus.APPROVED, 2_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(first, second));

        service.recalculate(campaign);

        assertEquals(700_00L, first.getAccruedKopecks().longValue());
        assertEquals(300_00L, second.getAccruedKopecks().longValue());
        assertEquals(1_000_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void recalculate_zeroesNotApprovedApplications() {
        // Отклик успели одобрить и начислить 1 750 $, а потом отклонили — сумма должна уйти
        Campaign campaign = campaign(350_00, 10_000_00);
        Application rejected = application(ApplicationStatus.REJECTED, 5_000, 1_750_00);
        Application pending = application(ApplicationStatus.PENDING, 3_000, 0);
        Application approved = application(ApplicationStatus.APPROVED, 1_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(rejected, pending, approved));

        service.recalculate(campaign);

        assertEquals(0L, rejected.getAccruedKopecks().longValue());
        assertEquals(0L, pending.getAccruedKopecks().longValue());
        assertEquals(350_00L, approved.getAccruedKopecks().longValue());
        assertEquals(350_00L, campaign.getSpentKopecks().longValue());
        verify(saverApplication).save(rejected);
        // У неодобренного и так был ноль — лишний UPDATE не нужен
        verify(saverApplication, never()).save(pending);
    }

    @Test
    void recalculate_spentIsSumOfAccruals() {
        // COMPLETED начисляется наравне с APPROVED: работа сдана и оплачена
        Campaign campaign = campaign(350_00, 100_000_00);
        Application approved = application(ApplicationStatus.APPROVED, 1_000, 0);
        Application completed = application(ApplicationStatus.COMPLETED, 2_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(approved, completed));

        service.recalculate(campaign);

        assertEquals(350_00L + 700_00L, campaign.getSpentKopecks().longValue());
        verify(saverCampaign).save(campaign);
    }

    @Test
    void recalculate_withoutApplicationsResetsSpent() {
        // Единственный отклик удалили — потраченным ничего остаться не должно
        Campaign campaign = campaign(350_00, 1_000_00);
        campaign.setSpentKopecks(700_00L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of());

        service.recalculate(campaign);

        assertEquals(0L, campaign.getSpentKopecks().longValue());
        verify(saverCampaign).save(campaign);
    }

    @Test
    void recalculate_skipsVideosBelowPaidViewsThreshold() {
        Campaign campaign = campaign(350_00, 100_000_00);
        campaign.setMinPaidViews(1_000L);
        Application belowThreshold = application(ApplicationStatus.APPROVED, 999, 300_00);
        Application atThreshold = application(ApplicationStatus.APPROVED, 1_000, 0);
        Application aboveThreshold = application(ApplicationStatus.APPROVED, 4_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(belowThreshold, atThreshold, aboveThreshold));

        service.recalculate(campaign);

        assertEquals(0L, belowThreshold.getAccruedKopecks().longValue());
        assertEquals(350_00L, atThreshold.getAccruedKopecks().longValue());
        assertEquals(1_400_00L, aboveThreshold.getAccruedKopecks().longValue());
        assertEquals(1_750_00L, campaign.getSpentKopecks().longValue());
        verify(saverApplication).save(belowThreshold);
    }

    @Test
    void recalculate_withoutThresholdPaysEveryView() {
        Campaign campaign = campaign(350_00, 100_000_00);
        Application tiny = application(ApplicationStatus.APPROVED, 10, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(tiny));

        service.recalculate(campaign);

        assertEquals(3_50L, tiny.getAccruedKopecks().longValue());
    }

    @Test
    void recalculate_paysAllViewsWhateverTheGeography() {
        Campaign campaign = campaign(350_00, 100_000_00);
        Application withoutGeography = application(ApplicationStatus.APPROVED, 1_000, 0);
        Application mixed = application(ApplicationStatus.APPROVED, 2_000, 0);
        mixed.setCountryViews(Map.of("RU", 1_000L, "US", 1_000L));
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(withoutGeography, mixed));

        service.recalculate(campaign);

        assertEquals(350_00L, withoutGeography.getAccruedKopecks().longValue());
        assertEquals(700_00L, mixed.getAccruedKopecks().longValue());
        assertEquals(1_050_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void recalculate_snapshotWorkUsesFrozenViewsAndReservedRate() {
        // «Ссылка и промокод»: 10 000 просмотров зафиксированы при подаче, потом ролик набрал 50 000 — не в счёт.
        // Ссылка подтверждена, промокод ждёт проверки: бюджет занят под полную ставку 50 + 30 + 20 $
        Campaign campaign = snapshotCampaign(100_000_00);
        Application work = snapshotWork(ApplicationStatus.APPROVED, 10_000);
        work.setViews(50_000L);
        work.link().setState(PlacementState.VERIFIED);
        work.promo().setState(PlacementState.PENDING);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(work));

        service.recalculate(campaign);

        assertEquals(1_000_00L, work.getAccruedKopecks().longValue());

        // Промокод не подтвердили — его часть освобождает бюджет, база и ссылка остаются
        work.promo().setState(PlacementState.REJECTED);
        service.recalculate(campaign);
        assertEquals(800_00L, work.getAccruedKopecks().longValue());
        assertEquals(800_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void recalculate_snapshotWorkCappedPerVideoAndByBudget() {
        Campaign campaign = snapshotCampaign(1_200_00);
        campaign.setMaxRewardPerVideoKopecks(700_00L);
        Application first = snapshotWork(ApplicationStatus.APPROVED, 10_000);
        first.link().setState(PlacementState.EARNED);
        first.promo().setState(PlacementState.EARNED);
        Application second = snapshotWork(ApplicationStatus.APPROVED, 10_000);
        Application pending = snapshotWork(ApplicationStatus.PENDING, 10_000);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(first, second, pending));

        service.recalculate(campaign);

        assertEquals(700_00L, first.getAccruedKopecks().longValue());
        assertEquals(500_00L, second.getAccruedKopecks().longValue());
        assertEquals(0L, pending.getAccruedKopecks().longValue());
        assertEquals(1_200_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void recalculate_paysNoMoreThanMaxPaidViewsPerVideo() {
        // Потолок 3 000 просмотров за ролик: вирусный ролик оплачивается по потолку, остальные — целиком
        Campaign campaign = campaign(350_00, 100_000_00);
        campaign.setMaxPaidViews(3_000L);
        Application viral = application(ApplicationStatus.APPROVED, 1_000_000, 0);
        Application atCap = application(ApplicationStatus.APPROVED, 3_000, 0);
        Application small = application(ApplicationStatus.APPROVED, 1_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId()))
                .thenReturn(List.of(viral, atCap, small));

        service.recalculate(campaign);

        assertEquals(1_050_00L, viral.getAccruedKopecks().longValue());
        assertEquals(1_050_00L, atCap.getAccruedKopecks().longValue());
        assertEquals(350_00L, small.getAccruedKopecks().longValue());
        assertEquals(2_450_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void recalculate_minThresholdCheckedOnRealViewsBeforeCap() {
        // Порог оплаты сравнивается с настоящими просмотрами, потолок срезает только оплату
        Campaign campaign = campaign(350_00, 100_000_00);
        campaign.setMinPaidViews(2_000L);
        campaign.setMaxPaidViews(2_000L);
        Application below = application(ApplicationStatus.APPROVED, 1_999, 0);
        Application above = application(ApplicationStatus.APPROVED, 50_000, 0);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(below, above));

        service.recalculate(campaign);

        assertEquals(0L, below.getAccruedKopecks().longValue());
        assertEquals(700_00L, above.getAccruedKopecks().longValue());
    }

    @Test
    void recalculate_snapshotWorkCappedByMaxPaidViews() {
        // «Ссылка и промокод»: 10 000 просмотров при подаче, потолок 4 000 — полная ставка 100 $ за тысячу от 4 000
        Campaign campaign = snapshotCampaign(100_000_00);
        campaign.setMaxPaidViews(4_000L);
        Application work = snapshotWork(ApplicationStatus.APPROVED, 10_000);
        work.link().setState(PlacementState.EARNED);
        work.promo().setState(PlacementState.EARNED);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(work));

        service.recalculate(campaign);

        assertEquals(400_00L, work.getAccruedKopecks().longValue());
        assertEquals(400_00L, campaign.getSpentKopecks().longValue());
    }

    @Test
    void brandUsesFrozenTermsOneBonusAndLeavesOtherReservationsUntouched() {
        Campaign campaign = campaign(100_00, 2_500);
        campaign.setBrandAccounts(true);
        campaign.setMinPaidViews(100_000L);
        Application work = application(ApplicationStatus.PENDING, 20_000, 0);
        work.setBrandTaskId(UUID.randomUUID());
        work.setCampaign(campaign);
        work.setSubmittedAt(Instant.now());
        work.setBillingViews(1_249L);
        work.setTermsSource("SUBMISSION");
        work.setBaseRateKopecks(401L);
        work.setTermsMaxRewardKopecks(1_000L);
        when(getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId())).thenReturn(List.of(work));
        when(brandBilling.reserved(campaign.getId())).thenReturn(2_500L);
        // Считаем каждый просмотр и отбрасываем только доли цента.
        assertEquals(500L, service.previewApproval(work));
        assertEquals(0L, work.accrued());
        work.setStatus(ApplicationStatus.APPROVED);
        work.setBrandBonusKopecks(500L);
        work.setPayoutReductionPercent(10);
        when(brandBilling.reserved(campaign.getId())).thenReturn(1_000L);
        service.recalculate(campaign);
        service.recalculate(campaign);
        assertEquals(950L, work.accrued());
        assertEquals(950L, campaign.getSpentKopecks().longValue());
        // Даже при повторной сверке нельзя занять деньги соседней выдачи.
        when(brandBilling.reserved(campaign.getId())).thenReturn(1_700L);
        service.recalculate(campaign);
        assertEquals(800L, work.accrued());
    }

    private Campaign snapshotCampaign(long budgetKopecks) {
        Campaign campaign = campaign(50_00, budgetKopecks);
        campaign.setPaymentModel(PaymentModel.SNAPSHOT);
        return campaign;
    }

    private Application snapshotWork(ApplicationStatus status, long billingViews) {
        Application work = application(status, billingViews, 0);
        work.setBaseRateKopecks(50_00L);
        work.setLinkBonusKopecks(30_00L);
        work.setPromoBonusKopecks(20_00L);
        work.setBillingViews(billingViews);
        work.setSubmittedAt(Instant.now());
        return work;
    }

    private Campaign campaign(long ratePerThousandKopecks, long budgetKopecks) {
        return Campaign.builder()
                .id(UUID.randomUUID())
                .ratePerThousandKopecks(ratePerThousandKopecks)
                .budgetKopecks(budgetKopecks)
                .spentKopecks(0L)
                .build();
    }

    private Application application(ApplicationStatus status, long views, long accruedKopecks) {
        return Application.builder()
                .id(UUID.randomUUID())
                .creator(creator)
                .status(status)
                .views(views)
                .accruedKopecks(accruedKopecks)
                .build();
    }
}
