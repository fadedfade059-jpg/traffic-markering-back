package ru.trafficmarkering.service.earnings.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.earnings.CreatorWalletDTO;
import ru.trafficmarkering.dto.earnings.PayoutCreateRequestDTO;
import ru.trafficmarkering.dto.rate.UsdtRateDTO;
import ru.trafficmarkering.dto.wallet.OperationDetailDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.application.ViewSource;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.repository.GetterViewSnapshot;
import ru.trafficmarkering.service.fraud.CreatorTrustService;
import ru.trafficmarkering.service.partner.ReferralRewardService;
import ru.trafficmarkering.service.rate.UsdtRateService;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.PlacementState;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.PaymentModel;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterTransfer;
import ru.trafficmarkering.repository.GetterWallet;
import ru.trafficmarkering.repository.GetterWalletTransaction;
import ru.trafficmarkering.repository.SaverApplication;
import ru.trafficmarkering.repository.SaverTransfer;
import ru.trafficmarkering.repository.SaverWallet;
import ru.trafficmarkering.repository.SaverWalletTransaction;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.wallet.WalletLedger;
import ru.trafficmarkering.service.wallet.impl.WalletLedgerTestSupport;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EarningsServiceImplTest {

    private static final String TRON = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE";

    private final GetterWallet getterWallet = mock(GetterWallet.class);
    private final SaverWallet saverWallet = mock(SaverWallet.class);
    private final GetterWalletTransaction getterWalletTransaction = mock(GetterWalletTransaction.class);
    private final SaverWalletTransaction saverWalletTransaction = mock(SaverWalletTransaction.class);
    private final GetterTransfer getterTransfer = mock(GetterTransfer.class);
    private final SaverTransfer saverTransfer = mock(SaverTransfer.class);
    private final GetterApplication getterApplication = mock(GetterApplication.class);
    private final SaverApplication saverApplication = mock(SaverApplication.class);
    private final CurrentUserService currentUserService = mock(CurrentUserService.class);
    private final FileStorage fileStorage = mock(FileStorage.class);
    private final GetterViewSnapshot getterViewSnapshot = mock(GetterViewSnapshot.class);
    private final CreatorTrustService creatorTrustService = mock(CreatorTrustService.class);
    private final FraudProperties fraudProperties = new FraudProperties();
    private final UsdtRateService usdtRateService = mock(UsdtRateService.class);
    private final ReferralRewardService referrals = mock(ReferralRewardService.class);
    private final PayoutFunding funding = mock(PayoutFunding.class);

    private final WalletLedger ledger = WalletLedgerTestSupport.ledger(getterWallet, saverWallet, getterWalletTransaction, saverWalletTransaction);
    private final EarningsServiceImpl service = new EarningsServiceImpl(ledger,
            WalletLedgerTestSupport.reader(getterTransfer, fileStorage), getterWalletTransaction,
            getterTransfer, saverTransfer, getterApplication, saverApplication, currentUserService,
            getterViewSnapshot, creatorTrustService, fraudProperties, usdtRateService, new CommissionProperties(),
            mock(CampaignAccrualService.class), funding,
            mock(ru.trafficmarkering.repository.GetterCampaign.class), referrals,
            mock(ru.trafficmarkering.service.promo.PromoService.class));

    private final User creator = User.builder().id(1L).username("anna@traffic.ru").name("Аня").role(Role.CREATOR).build();
    private final Wallet wallet = Wallet.builder().id(10L).user(creator).balanceKopecks(7_000_00L).build();
    private final Map<UUID, Application> lockable = new HashMap<>();

    @BeforeEach
    void setUp() {
        when(saverWallet.save(any(Wallet.class))).thenAnswer(inv -> inv.getArgument(0));
        when(saverWalletTransaction.save(any(WalletTransaction.class))).thenAnswer(inv -> {
            WalletTransaction transaction = inv.getArgument(0);
            if (transaction.getId() == null) {
                transaction.setId(100L);
            }
            return transaction;
        });
        when(saverTransfer.save(any(Transfer.class))).thenAnswer(inv -> inv.getArgument(0));
        when(saverApplication.save(any(Application.class))).thenAnswer(inv -> inv.getArgument(0));
        when(getterApplication.getByIdForUpdate(any()))
                .thenAnswer(inv -> Optional.ofNullable(lockable.get(inv.<UUID>getArgument(0))));
        when(getterWallet.getByUserId(1L)).thenReturn(Optional.of(wallet));
        when(getterWallet.getByUserIdForUpdate(1L)).thenReturn(Optional.of(wallet));
        when(getterWallet.getByIdForUpdate(10L)).thenReturn(Optional.of(wallet));
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(fileStorage.presignedUrl(any())).thenAnswer(inv -> "https://s3/" + inv.getArgument(0));
        // Базовые тесты — без окна удержания и с проверенным креатором; антифрод проверяется отдельно
        when(creatorTrustService.levelOf(any())).thenReturn(TrustLevel.TRUSTED);
        when(creatorTrustService.levelForUpdate(any())).thenReturn(TrustLevel.TRUSTED);
        when(usdtRateService.current()).thenReturn(new UsdtRateDTO(
                BigDecimal.ONE, BigDecimal.ONE, Instant.now().toString(), "fixed"));
        ReflectionTestUtils.setField(service, "holdDays", 0);
        ReflectionTestUtils.setField(service, "minPayoutUsd", 10L);
    }

    private static PayoutCreateRequestDTO tronRequest(long amount, String address) {
        return PayoutCreateRequestDTO.builder().amountKopecks(amount).network(PayoutNetwork.TRC20)
                .walletAddress(address).expectedTransferKopecks(amount - (amount + 5) / 10 - 550).build();
    }

    private WalletTransaction payout(long amount, WalletTransactionStatus status) {
        return WalletTransaction.builder().id(100L).publicId("PO000100").wallet(wallet).type(WalletTransactionType.PAYOUT)
                .amountKopecks(-amount).balanceAfterKopecks(wallet.balance()).status(status)
                .comment("USDT TRC-20 → " + TRON).createdAt(Instant.now()).build();
    }

    @Test
    void requestPayoutReservesMoneyAndCreatesPendingRequest() {
        OperationDetailDTO detail = service.requestPayout(
                tronRequest(5_000_00L, " " + TRON + " "));

        assertThat(wallet.balance()).isEqualTo(2_000_00L);
        assertThat(detail.transaction().type()).isEqualTo("PAYOUT");
        assertThat(detail.transaction().status()).isEqualTo("PENDING");
        assertThat(detail.transaction().amountKopecks()).isEqualTo(-5_000_00L);
        assertThat(detail.transfer().tronAddress()).isEqualTo(TRON);
        assertThat(detail.transfer().usdtRate()).isEqualByComparingTo("1");
        assertThat(detail.transfer().commissionKopecks()).isEqualTo(500_00L);
        assertThat(detail.transfer().transferKopecks()).isEqualTo(4_494_50L);
        assertThat(detail.transfer().networkFeeKopecks()).isEqualTo(550L);
        assertThat(detail.transfer().network()).isEqualTo(PayoutNetwork.TRC20);
        assertThat(detail.transaction().source().label()).isEqualTo("Кошелёк креатора · Аня");
        assertThat(detail.transaction().destination().label()).isEqualTo("TRON · " + TRON);
        ArgumentCaptor<Transfer> saved = ArgumentCaptor.forClass(Transfer.class);
        verify(saverTransfer).save(saved.capture());
        assertThat(saved.getValue().getTransaction().getStatus()).isEqualTo(WalletTransactionStatus.PENDING);
    }

    @Test
    void requestPayoutAcceptsExactlyTheMinimum() {
        OperationDetailDTO detail = service.requestPayout(
                tronRequest(10_00L, TRON));

        assertThat(detail.transaction().amountKopecks()).isEqualTo(-10_00L);
        assertThat(wallet.balance()).isEqualTo(6_990_00L);
    }

    @Test
    void requestPayoutRefusesZeroOrNegativeNetEvenIfTheMinimumIsLowered() {
        ReflectionTestUtils.setField(service, "minPayoutUsd", 1L);
        for (long amount : List.of(611L, 610L)) {
            assertThatThrownBy(() -> service.requestPayout(tronRequest(amount, TRON)))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("после комиссий");
        }
        verify(saverTransfer, never()).save(any());
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
    }

    @Test
    void requestPayoutRejectsAmountBelowMinimum() {
        assertThatThrownBy(() -> service.requestPayout(
                tronRequest(9_99L, TRON)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Минимальная сумма вывода — 10\u00A0$")
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void requestPayoutRejectsNonTronAddress() {
        assertThatThrownBy(() -> service.requestPayout(
                tronRequest(5_000_00L, "0x1234")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("TRON");
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void requestPayoutRejectsMoreThanAvailable() {
        assertThatThrownBy(() -> service.requestPayout(
                tronRequest(7_000_01L, TRON)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
    }

    @Test
    void cancelPayoutReturnsMoneyOnlyWhilePending() {
        WalletTransaction pending = payout(5_000_00L, WalletTransactionStatus.PENDING);
        wallet.setBalanceKopecks(2_000_00L);
        when(getterWalletTransaction.getByPublicIdForUpdate("PO000100")).thenReturn(Optional.of(pending));
        when(getterTransfer.getByTransactionId(100L))
                .thenReturn(Optional.of(Transfer.builder().transaction(pending).tronAddress(TRON).build()));

        OperationDetailDTO detail = service.cancelPayout("PO000100");

        assertThat(detail.transaction().status()).isEqualTo("CANCELLED");
        assertThat(wallet.balance()).isEqualTo(7_000_00L);

        assertThatThrownBy(() -> service.cancelPayout("PO000100"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void confirmPayoutRequiresSentStatus() {
        WalletTransaction pending = payout(5_000_00L, WalletTransactionStatus.PENDING);
        when(getterWalletTransaction.getByPublicIdForUpdate("PO000100")).thenReturn(Optional.of(pending));

        assertThatThrownBy(() -> service.confirmPayout("PO000100"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        verify(referrals, never()).reward(any(), any());
        pending.setStatus(WalletTransactionStatus.SENT);
        Transfer transfer = Transfer.builder().transaction(pending).tronAddress(TRON).build();
        when(getterTransfer.getByTransactionId(100L)).thenReturn(Optional.of(transfer));

        OperationDetailDTO detail = service.confirmPayout("PO000100");

        assertThat(detail.transaction().status()).isEqualTo("CONFIRMED");
        verify(referrals).reward(pending, transfer);
        assertThat(transfer.getConfirmedAt()).isNotNull();
        assertThat(transfer.getClosedAt()).isNotNull();
    }

    @Test
    void foreignOperationLooksMissing() {
        User other = User.builder().id(2L).username("other@traffic.ru").name("Кто-то").role(Role.CREATOR).build();
        WalletTransaction foreign = payout(5_000_00L, WalletTransactionStatus.PENDING);
        foreign.setWallet(Wallet.builder().id(11L).user(other).balanceKopecks(0L).build());
        when(getterWalletTransaction.getByPublicIdWithDetails("PO000100")).thenReturn(Optional.of(foreign));
        when(getterWalletTransaction.getByPublicIdForUpdate("PO000100")).thenReturn(Optional.of(foreign));

        assertThatThrownBy(() -> service.myOperation("PO000100"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThatThrownBy(() -> service.cancelPayout("PO000100"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void myWalletSplitsReservedPaidOutEarnedAndPending() {
        when(getterWalletTransaction.getByWalletId(10L)).thenReturn(List.of(
                WalletTransaction.builder().type(WalletTransactionType.EARNING).amountKopecks(9_000_00L)
                        .status(WalletTransactionStatus.DONE).build(),
                WalletTransaction.builder().type(WalletTransactionType.EARNING).amountKopecks(3_000_00L)
                        .status(WalletTransactionStatus.DONE).build(),
                payout(5_000_00L, WalletTransactionStatus.SENT),
                payout(5_000_00L, WalletTransactionStatus.CONFIRMED),
                payout(5_000_00L, WalletTransactionStatus.REJECTED)));
        Campaign campaign = campaign();
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(
                application(campaign, 1_500_00L, 0L),
                application(campaign, 700_00L, 700_00L),
                application(campaign, 200_00L, 300_00L)));

        CreatorWalletDTO dto = service.myWallet();

        assertThat(dto.balanceKopecks()).isEqualTo(7_000_00L);
        assertThat(dto.earnedKopecks()).isEqualTo(12_000_00L);
        assertThat(dto.reservedKopecks()).isEqualTo(5_000_00L);
        assertThat(dto.paidOutKopecks()).isEqualTo(5_000_00L);
        assertThat(dto.pendingKopecks()).isEqualTo(1_500_00L);
        assertThat(dto.payoutAvailable()).isTrue();
    }

    @Test
    void myWalletCountsOnlyPostedReferralRewardsAndReadsAllPayoutPartsOnce() {
        when(getterWalletTransaction.getByWalletId(10L)).thenReturn(List.of(
                WalletTransaction.builder().type(WalletTransactionType.REFERRAL_REWARD)
                        .status(WalletTransactionStatus.DONE).amountKopecks(800L).build(),
                WalletTransaction.builder().type(WalletTransactionType.REFERRAL_REWARD)
                        .status(WalletTransactionStatus.DONE).amountKopecks(700L).build(),
                WalletTransaction.builder().type(WalletTransactionType.REFERRAL_REWARD)
                        .status(WalletTransactionStatus.PENDING).amountKopecks(500L).build(),
                WalletTransaction.builder().type(WalletTransactionType.REFERRAL_REWARD)
                        .status(WalletTransactionStatus.REJECTED).amountKopecks(300L).build(),
                payout(1_000L, WalletTransactionStatus.PENDING),
                payout(2_000L, WalletTransactionStatus.CONFIRMED)));
        var known = new CreatorWalletDTO.ReferralPart("PO000100", 1_000L, 400L);
        when(funding.referralParts(10L)).thenReturn(List.of(known));

        var dto = service.myWallet();
        assertThat(dto.referralEarnedKopecks()).isEqualTo(1_500L);
        assertThat(dto.payoutReferrals()).containsExactly(known);
        assertThat(dto.earnedKopecks()).isZero();
        assertThat(dto.balanceKopecks()).isEqualTo(7_000_00L);
        assertThat(dto.reservedKopecks()).isEqualTo(1_000L);
        assertThat(dto.paidOutKopecks()).isEqualTo(2_000L);
        verify(getterWalletTransaction).getByWalletId(10L);
        verify(funding).referralParts(10L);
        verify(funding, never()).reserve(any());
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void myWalletOffersPayoutOnlyFromMinimum() {
        wallet.setBalanceKopecks(9_99L);
        assertThat(service.myWallet().payoutAvailable()).isFalse();

        wallet.setBalanceKopecks(10_00L);
        CreatorWalletDTO dto = service.myWallet();
        assertThat(dto.payoutAvailable()).isTrue();
        assertThat(dto.minPayoutKopecks()).isEqualTo(10_00L);
    }

    @Test
    void reducedMinimumStillRequiresAPositiveNetOnAtLeastOneNetwork() {
        ReflectionTestUtils.setField(service, "minPayoutUsd", 1L);
        wallet.setBalanceKopecks(333L);
        assertThat(service.myWallet().payoutAvailable()).isFalse();
        wallet.setBalanceKopecks(334L);
        assertThat(service.myWallet().payoutAvailable()).isTrue();
    }

    @Test
    void walletHoldsExplainOnlyTheCreatorsOutstandingAmountsInStableOrder() {
        ReflectionTestUtils.setField(service, "holdDays", 5);
        Campaign offer = campaign();
        Instant approved = Instant.parse("2026-03-26T23:11:12Z");
        Application first = application(offer, 900, 200);
        first.setPublicId("AA01");
        first.setPlatform(Platform.TIKTOK);
        first.setModeratedAt(approved);
        Application second = application(offer, 300, 0);
        second.setPublicId("AA02");
        second.setModeratedAt(approved);
        second.setStatus(ApplicationStatus.COMPLETED);
        Application undated = application(offer, 210, 10);
        undated.setModeratedAt(null);
        undated.setPublicId("AA00");
        Application foreign = application(offer, 910, 0);
        foreign.setCreator(User.builder().id(2L).build());
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(undated, second, foreign, first,
                application(offer, 400, 400), application(offer, 40, 80)));

        var dto = service.myWallet();
        assertThat(dto.pendingKopecks()).isEqualTo(1_200L);
        assertThat(dto.holds()).extracting(CreatorWalletDTO.Hold::publicId).containsExactly("AA01", "AA02", "AA00");
        assertThat(dto.holds().getFirst()).isEqualTo(new CreatorWalletDTO.Hold("AA01", "Ролик про кофе",
                Platform.TIKTOK, 700L, approved, approved.plus(Duration.ofHours(120)), 900L, 200L, null, null));
        var normal = dto.holds().get(1);
        assertThat(normal.accruedKopecks()).isEqualTo(300L);
        assertThat(normal.creditedKopecks()).isZero();
        assertThat(normal.amountKopecks()).isEqualTo(300L);
        assertThat(normal.payoutReductionPercent()).isNull();
        assertThat(normal.payoutReductionReason()).isNull();
        assertThat(dto.holds().getLast().availableFrom()).isNull();
        assertThat(dto.holds().stream().mapToLong(CreatorWalletDTO.Hold::amountKopecks).sum()).isEqualTo(dto.pendingKopecks());
        verify(getterApplication).getByCreatorId(1L);
        verify(getterViewSnapshot, never()).getByApplicationId(any());
    }

    @Test
    void holdShowsRecordedReductionWithoutApplyingItAgainAndHidesOrphanReasons() {
        Application reduced = application(campaign(), 753, 203);
        reduced.setPublicId("REDUCED");
        reduced.setPayoutReductionPercent(25);
        reduced.setPayoutReductionReason("Нет звука");
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(reduced));
        var dto = service.myWallet();
        var row = dto.holds().getFirst();
        assertThat(row.payoutReductionPercent()).isEqualTo(25);
        assertThat(row.payoutReductionReason()).isEqualTo("Нет звука");
        assertThat(row.accruedKopecks()).isEqualTo(753L);
        assertThat(row.creditedKopecks()).isEqualTo(203L);
        assertThat(row.amountKopecks()).isEqualTo(550L);
        assertThat(dto.pendingKopecks()).isEqualTo(550L);
        for (Integer invalid : new Integer[]{null, -1, 0, 100}) {
            reduced.setPayoutReductionPercent(invalid);
            var original = service.myWallet().holds().getFirst();
            assertThat(original.payoutReductionPercent()).isNull();
            assertThat(original.payoutReductionReason()).isNull();
            assertThat(original.amountKopecks()).isEqualTo(550L);
        }
        verify(getterViewSnapshot, never()).getByApplicationId(any());
        verify(saverApplication, never()).save(any());
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void walletDoesNotPromiseADateForManualReviewOrConditionalPlacement() {
        ReflectionTestUtils.setField(service, "holdDays", 5);
        when(creatorTrustService.levelOf(1L)).thenReturn(TrustLevel.RESTRICTED);
        Application review = application(campaign(), 100, 0);
        review.setPublicId("REVIEW");
        Application bonus = application(campaign(), 800, 500);
        bonus.setPublicId("BONUS");
        bonus.setFraudStatus(FraudStatus.VERIFIED);
        bonus.setSubmittedAt(bonus.getModeratedAt().minusSeconds(10));
        bonus.setBillingViews(1_000L);
        bonus.setBillingSnapshot(snapshot(bonus, bonus.getSubmittedAt(), 1_000L));
        bonus.setBaseRateKopecks(500L);
        bonus.setLinkBonusKopecks(300L);
        bonus.link().setState(PlacementState.VERIFIED);
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(review, bonus));
        var dto = service.myWallet();
        assertThat(dto.pendingKopecks()).isEqualTo(400L);
        assertThat(dto.holds()).hasSize(2).allSatisfy(row -> assertThat(row.availableFrom()).isNull());
        bonus.link().setState(PlacementState.EARNED);
        assertThat(service.myWallet().holds().getFirst().availableFrom())
                .isEqualTo(bonus.getModeratedAt().plus(Duration.ofHours(120)));
        verify(getterViewSnapshot, never()).getByApplicationId(any());
    }

    @Test
    void myWalletSkipsFrozenAndRejectedApplicationsInPending() {
        Campaign campaign = campaign();
        Application clean = application(campaign, 1_000_00L, 0L);
        Application suspicious = application(campaign, 400_00L, 0L);
        suspicious.setFraudStatus(FraudStatus.SUSPICIOUS);
        Application fraud = application(campaign, 300_00L, 0L);
        fraud.setFraudStatus(FraudStatus.FRAUD);
        Application rejected = application(campaign, 200_00L, 0L);
        rejected.setStatus(ApplicationStatus.REJECTED);
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(clean, suspicious, fraud, rejected));

        assertThat(service.myWallet().pendingKopecks()).isEqualTo(1_000_00L);
    }

    @Test
    void myWalletHidesPayoutAndPendingForBlockedCreator() {
        when(creatorTrustService.levelOf(1L)).thenReturn(TrustLevel.BLOCKED);
        Campaign campaign = campaign();
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application(campaign, 1_000_00L, 0L)));

        CreatorWalletDTO dto = service.myWallet();

        assertThat(dto.balanceKopecks()).isEqualTo(7_000_00L);
        assertThat(dto.pendingKopecks()).isZero();
        assertThat(dto.holds()).isEmpty();
        assertThat(dto.payoutAvailable()).isFalse();
    }

    @Test
    void requestPayoutIsForbiddenForBlockedCreator() {
        when(creatorTrustService.levelOf(1L)).thenReturn(TrustLevel.BLOCKED);

        assertThatThrownBy(() -> service.requestPayout(
                tronRequest(1_000_00L, TRON)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("заблокирован");
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
    }

    @Test
    void manualBlockWhileReadingRateStopsPayoutBeforeReservation() {
        when(creatorTrustService.levelForUpdate(1L)).thenReturn(TrustLevel.BLOCKED);
        assertThatThrownBy(() -> service.requestPayout(tronRequest(1_000_00L, TRON)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("заблокирован");
        var order = inOrder(creatorTrustService, usdtRateService);
        order.verify(creatorTrustService).levelOf(1L);
        order.verify(usdtRateService).current();
        order.verify(creatorTrustService).levelForUpdate(1L);
        verify(getterWallet, never()).getByUserIdForUpdate(any());
        verify(saverWalletTransaction, never()).save(any());
        verify(saverTransfer, never()).save(any());
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
    }

    @Test
    void creditAccruedMovesOnlyUncreditedDeltaIntoWallet() {
        Campaign campaign = campaign();
        Application fresh = application(campaign, 1_200_00L, 0L);
        Application partly = application(campaign, 800_00L, 500_00L);
        when(getterApplication.getCreditable()).thenReturn(List.of(fresh, partly));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(fresh, partly));

        int credited = service.creditAccrued();

        var order = inOrder(getterApplication, creatorTrustService, getterWallet);
        order.verify(getterApplication).getByIdForUpdate(fresh.getId());
        order.verify(getterApplication).getByIdForUpdate(partly.getId());
        order.verify(creatorTrustService).levelForUpdate(1L);
        order.verify(getterWallet).getByUserIdForUpdate(1L);
        assertThat(credited).isEqualTo(2);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 1_200_00L + 300_00L);
        assertThat(fresh.getCreditedKopecks()).isEqualTo(1_200_00L);
        assertThat(partly.getCreditedKopecks()).isEqualTo(800_00L);
        ArgumentCaptor<WalletTransaction> saved = ArgumentCaptor.forClass(WalletTransaction.class);
        verify(saverWalletTransaction, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).allSatisfy(transaction -> {
            assertThat(transaction.getType()).isEqualTo(WalletTransactionType.EARNING);
            assertThat(transaction.getStatus()).isEqualTo(WalletTransactionStatus.DONE);
            assertThat(transaction.getCampaign()).isSameAs(campaign);
        });
    }

    @Test
    void creditAccruedSkipsApplicationsWithoutNewMoney() {
        Campaign campaign = campaign();
        Application settled = application(campaign, 500_00L, 500_00L);
        when(getterApplication.getCreditable()).thenReturn(List.of(settled));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(settled));

        assertThat(service.creditAccrued()).isZero();
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void creditAccruedTakesCreditedAmountFromLockedRowNotFromStaleList() {
        Campaign campaign = campaign();
        Application stale = application(campaign, 500_00L, 0L);
        Application locked = Application.builder().id(stale.getId()).campaign(campaign).creator(creator)
                .status(ApplicationStatus.APPROVED).accruedKopecks(500_00L).creditedKopecks(500_00L).build();
        when(getterApplication.getByIdForUpdate(stale.getId())).thenReturn(Optional.of(locked));
        when(getterApplication.getCreditable()).thenReturn(List.of(stale));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(stale));

        assertThat(service.creditAccrued()).isZero();
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void creditAccruedSkipsApplicationDeletedBeforeLock() {
        Campaign campaign = campaign();
        Application gone = application(campaign, 500_00L, 0L);
        when(getterApplication.getByIdForUpdate(gone.getId())).thenReturn(Optional.empty());
        when(getterApplication.getCreditable()).thenReturn(List.of(gone));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(gone));

        assertThat(service.creditAccrued()).isZero();
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void creditAccruedCreditsSmallAmountsWithoutCampaignThreshold() {
        Campaign campaign = campaign();
        Application small = application(campaign, 1_00L, 0L);
        when(getterApplication.getCreditable()).thenReturn(List.of(small));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 1_00L);
        assertThat(small.getCreditedKopecks()).isEqualTo(1_00L);
    }

    @Test
    void creditAccruedSumsCreatorApplicationsAcrossCampaign() {
        Campaign campaign = campaign();
        Application first = application(campaign, 1_600_00L, 0L);
        Application second = application(campaign, 1_500_00L, 0L);
        when(getterApplication.getCreditable()).thenReturn(List.of(first, second));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(first, second));

        assertThat(service.creditAccrued()).isEqualTo(2);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 3_100_00L);
    }

    @Test
    void creditAccruedFreezesSuspiciousAndFraudApplications() {
        Campaign campaign = campaign();
        Application suspicious = application(campaign, 1_000_00L, 0L);
        suspicious.setFraudStatus(FraudStatus.SUSPICIOUS);
        Application fraud = application(campaign, 1_000_00L, 0L);
        fraud.setFraudStatus(FraudStatus.FRAUD);
        Application verified = application(campaign, 500_00L, 0L);
        verified.setFraudStatus(FraudStatus.VERIFIED);
        when(getterApplication.getCreditable()).thenReturn(List.of(suspicious, fraud, verified));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(suspicious, fraud, verified));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 500_00L);
        assertThat(suspicious.getCreditedKopecks()).isZero();
        assertThat(fraud.getCreditedKopecks()).isZero();
    }

    @Test
    void creditAccruedSkipsBlockedCreatorEntirely() {
        when(creatorTrustService.levelForUpdate(1L)).thenReturn(TrustLevel.BLOCKED);
        Campaign campaign = campaign();
        Application clean = application(campaign, 1_000_00L, 0L);
        when(getterApplication.getCreditable()).thenReturn(List.of(clean));

        assertThat(service.creditAccrued()).isZero();
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
        verify(getterWallet, never()).getByUserIdForUpdate(any());
    }

    @Test
    void creditAccruedRequiresManualVerificationForRestrictedCreator() {
        when(creatorTrustService.levelForUpdate(1L)).thenReturn(TrustLevel.RESTRICTED);
        Campaign campaign = campaign();
        Application clean = application(campaign, 1_000_00L, 0L);
        Application verified = application(campaign, 300_00L, 0L);
        verified.setFraudStatus(FraudStatus.VERIFIED);
        when(getterApplication.getCreditable()).thenReturn(List.of(clean, verified));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(clean, verified));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 300_00L);
        assertThat(clean.getCreditedKopecks()).isZero();
    }

    @Test
    void creditAccrued_reducesOnlyMaturedViewsAndNeverReducesTheBudgetCapTwice() {
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setRatePerThousandKopecks(100L);
        // Бюджет ограничил начисление до 200 центов, модератор снизил его на 25% до 150.
        Application work = application(campaign, 150L, 0L);
        work.setPayoutReductionPercent(25);
        Instant now = Instant.now();
        when(getterViewSnapshot.getByApplicationId(work.getId()))
                .thenReturn(List.of(snapshot(work, now, 3_000), snapshot(work, now.minus(Duration.ofDays(8)), 1_000)))
                .thenReturn(List.of(snapshot(work, now.minus(Duration.ofDays(8)), 3_000)));
        when(getterApplication.getCreditable()).thenReturn(List.of(work));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(work.getCreditedKopecks()).isEqualTo(75L);
        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(work.getCreditedKopecks()).isEqualTo(150L);
        assertThat(service.creditAccrued()).isZero();
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 150L);
    }

    @Test
    void creditAccrued_reducesSnapshotBaseAndOnlyEarnedBonuses() {
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setPaymentModel(PaymentModel.SNAPSHOT);
        Application work = application(campaign, 640_00L, 0L);
        work.setPayoutReductionPercent(20);
        ApplicationViewSnapshot billing = snapshot(work, Instant.now().minus(Duration.ofDays(8)), 10_000L);
        submitted(work, billing, 10_000L);
        work.link().setState(PlacementState.VERIFIED);
        when(getterViewSnapshot.getByApplicationId(work.getId())).thenReturn(List.of(billing));
        when(getterApplication.getCreditable()).thenReturn(List.of(work));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(work.getCreditedKopecks()).isEqualTo(400_00L);
        work.link().setState(PlacementState.EARNED);
        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(work.getCreditedKopecks()).isEqualTo(640_00L);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 640_00L);
    }

    @Test
    void creditAccruedPaysOnlyViewsOlderThanHoldWindow() {
        // Ставка 100 $ за тысячу: неделю назад было 10 000 просмотров, сейчас 30 000 —
        // созрело только 1 000 $, остальное подождёт
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setRatePerThousandKopecks(100_00L);
        Application application = application(campaign, 3_000_00L, 0L);
        Instant now = Instant.now();
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, now.minus(Duration.ofHours(1)), 30_000L),
                snapshot(application, now.minus(Duration.ofDays(3)), 20_000L),
                snapshot(application, now.minus(Duration.ofDays(8)), 10_000L),
                snapshot(application, now.minus(Duration.ofDays(9)), 4_000L)));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 1_000_00L);
        assertThat(application.getCreditedKopecks()).isEqualTo(1_000_00L);

        // Следующей ночью замер трёхдневной давности ещё не созрел — нового зачисления нет
        assertThat(service.creditAccrued()).isZero();
    }

    @Test
    void creditAccruedHoldsEverythingWithoutMaturedSnapshot() {
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setRatePerThousandKopecks(100_00L);
        Application application = application(campaign, 3_000_00L, 0L);
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, Instant.now().minus(Duration.ofDays(2)), 30_000L)));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isZero();
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
    }

    @Test
    void creditAccruedUsesCurrentCountWhenPlatformRemovedViews() {
        // Неделю назад было 10 000, площадка списала ботов до 6 000 — платим по 6 000
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setRatePerThousandKopecks(100_00L);
        Application application = application(campaign, 1_000_00L, 0L);
        Instant now = Instant.now();
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, now.minus(Duration.ofHours(1)), 6_000L),
                snapshot(application, now.minus(Duration.ofDays(8)), 10_000L)));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 600_00L);
    }

    @Test
    void creditAccruedPaysAllMaturedViewsForNewCreator() {
        ReflectionTestUtils.setField(service, "holdDays", 7);
        fraudProperties.setNewCreatorMaxPayableViews(5_000L);
        when(creatorTrustService.levelForUpdate(1L)).thenReturn(TrustLevel.NEW);
        Campaign campaign = campaign();
        campaign.setRatePerThousandKopecks(100_00L);
        Application application = application(campaign, 2_000_00L, 0L);
        Instant now = Instant.now();
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, now.minus(Duration.ofHours(1)), 40_000L),
                snapshot(application, now.minus(Duration.ofDays(8)), 20_000L)));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 2_000_00L);
    }

    @Test
    void creditAccruedCapsMaturedViewsForRestrictedCreator() {
        ReflectionTestUtils.setField(service, "holdDays", 7);
        fraudProperties.setNewCreatorMaxPayableViews(5_000L);
        when(creatorTrustService.levelForUpdate(1L)).thenReturn(TrustLevel.RESTRICTED);
        Campaign campaign = campaign();
        campaign.setRatePerThousandKopecks(100_00L);
        Application application = application(campaign, 2_000_00L, 0L);
        application.setFraudStatus(FraudStatus.VERIFIED);
        Instant now = Instant.now();
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, now.minus(Duration.ofHours(1)), 40_000L),
                snapshot(application, now.minus(Duration.ofDays(8)), 20_000L)));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 500_00L);
    }

    @Test
    void creditAccruedSnapshotWorkPaysBaseUntilBonusEarned() {
        // «Ссылка и промокод»: 10 000 просмотров зафиксированы при подаче 8 дней назад, ставка 50 + 30 + 20 $.
        // Ссылка подтверждена, но срок размещения не кончился, промокод ждёт проверки — в кошелёк только база
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setPaymentModel(PaymentModel.SNAPSHOT);
        Application application = application(campaign, 1_000_00L, 0L);
        Instant now = Instant.now();
        ApplicationViewSnapshot billing = snapshot(application, now.minus(Duration.ofDays(8)), 10_400L);
        submitted(application, billing, 10_000L);
        application.link().setState(PlacementState.VERIFIED);
        application.promo().setState(PlacementState.PENDING);
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, now.minus(Duration.ofHours(1)), 30_000L), billing));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 500_00L);

        // Срок размещения прошёл, ссылку засчитали — следующей ночью доезжает её надбавка, рост просмотров не в счёт
        application.link().setState(PlacementState.EARNED);
        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 800_00L);
        assertThat(application.getCreditedKopecks()).isEqualTo(800_00L);
    }

    @Test
    void creditAccruedSnapshotWorkWaitsForHoldWindow() {
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setPaymentModel(PaymentModel.SNAPSHOT);
        Application application = application(campaign, 500_00L, 0L);
        ApplicationViewSnapshot billing = snapshot(application, Instant.now().minus(Duration.ofDays(2)), 10_000L);
        submitted(application, billing, 10_000L);
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(billing));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isZero();
        assertThat(wallet.balance()).isEqualTo(7_000_00L);
    }

    @Test
    void creditAccruedCapsMaturedViewsByCampaignMaxPaidViews() {
        // Созрело 20 000 просмотров, потолок кампании 5 000 за ролик — в кошелёк 500 $ при ставке 100 $
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setRatePerThousandKopecks(100_00L);
        campaign.setMaxPaidViews(5_000L);
        Application application = application(campaign, 500_00L, 0L);
        Instant now = Instant.now();
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, now.minus(Duration.ofHours(1)), 40_000L),
                snapshot(application, now.minus(Duration.ofDays(8)), 20_000L)));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 500_00L);
        assertThat(application.getCreditedKopecks()).isEqualTo(500_00L);
    }

    @Test
    void creditAccruedSnapshotWorkCappedByCampaignMaxPaidViews() {
        // «Ссылка и промокод»: при подаче 10 000 просмотров, потолок 4 000 — база 50 $ за тысячу даёт 200 $
        ReflectionTestUtils.setField(service, "holdDays", 7);
        Campaign campaign = campaign();
        campaign.setPaymentModel(PaymentModel.SNAPSHOT);
        campaign.setMaxPaidViews(4_000L);
        Application application = application(campaign, 400_00L, 0L);
        Instant now = Instant.now();
        ApplicationViewSnapshot billing = snapshot(application, now.minus(Duration.ofDays(8)), 10_000L);
        submitted(application, billing, 10_000L);
        application.link().setState(PlacementState.VERIFIED);
        application.promo().setState(PlacementState.PENDING);
        when(getterViewSnapshot.getByApplicationId(application.getId())).thenReturn(List.of(
                snapshot(application, now.minus(Duration.ofHours(1)), 30_000L), billing));
        when(getterApplication.getCreditable()).thenReturn(List.of(application));
        when(getterApplication.getByCreatorId(1L)).thenReturn(List.of(application));

        assertThat(service.creditAccrued()).isEqualTo(1);
        assertThat(wallet.balance()).isEqualTo(7_000_00L + 200_00L);
    }

    private static void submitted(Application application, ApplicationViewSnapshot billing, long billingViews) {
        application.setBaseRateKopecks(50_00L);
        application.setLinkBonusKopecks(30_00L);
        application.setPromoBonusKopecks(20_00L);
        application.setBillingSnapshot(billing);
        application.setBillingViews(billingViews);
        application.setSubmittedAt(billing.getCapturedAt());
    }

    private ApplicationViewSnapshot snapshot(Application application, Instant capturedAt, long views) {
        return ApplicationViewSnapshot.builder().application(application).capturedAt(capturedAt).views(views)
                .source(ViewSource.YOUTUBE_API).build();
    }

    private Campaign campaign() {
        return Campaign.builder().id(UUID.randomUUID()).title("Ролик про кофе").build();
    }

    private Application application(Campaign campaign, long accruedKopecks, long creditedKopecks) {
        Application application = Application.builder().id(UUID.randomUUID()).campaign(campaign).creator(creator)
                .status(ApplicationStatus.APPROVED).moderatedAt(Instant.now().minus(Duration.ofDays(7)))
                .accruedKopecks(accruedKopecks).creditedKopecks(creditedKopecks).build();
        lockable.put(application.getId(), application);
        return application;
    }
}
