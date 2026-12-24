package ru.trafficmarkering.service.wallet.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.trafficmarkering.service.wallet.TopUpAddresses;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.dto.wallet.OperationRowDTO;
import ru.trafficmarkering.dto.wallet.WalletDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.profile.CustomerProfile;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;
import ru.trafficmarkering.repository.CampaignTotals;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.GetterCustomerProfile;
import ru.trafficmarkering.repository.GetterTransfer;
import ru.trafficmarkering.repository.GetterWallet;
import ru.trafficmarkering.repository.GetterWalletTransaction;
import ru.trafficmarkering.repository.SaverTransfer;
import ru.trafficmarkering.repository.SaverWallet;
import ru.trafficmarkering.repository.SaverWalletTransaction;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.partner.ReferralRewardService;
import ru.trafficmarkering.service.storage.FileStorage;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Кабинет финансов и низкоуровневые операции кошелька: заведение, отмена проведённой операции */
class WalletFinanceViewsTest {

    private static final String TRON = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE";

    private final GetterWallet getterWallet = mock(GetterWallet.class);
    private final SaverWallet saverWallet = mock(SaverWallet.class);
    private final GetterWalletTransaction getterWalletTransaction = mock(GetterWalletTransaction.class);
    private final SaverWalletTransaction saverWalletTransaction = mock(SaverWalletTransaction.class);
    private final GetterTransfer getterTransfer = mock(GetterTransfer.class);
    private final GetterCampaign getterCampaign = mock(GetterCampaign.class);
    private final GetterCustomerProfile getterCustomerProfile = mock(GetterCustomerProfile.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final CurrentUserService currentUserService = mock(CurrentUserService.class);

    private final WalletLedgerImpl ledger = new WalletLedgerImpl(getterWallet, saverWallet, getterWalletTransaction,
            saverWalletTransaction, org.mockito.Mockito.mock(ru.trafficmarkering.service.promo.PromoClock.class));
    private final WalletServiceImpl service = new WalletServiceImpl(ledger,
            new OperationReaderImpl(getterTransfer, mock(FileStorage.class)),
            getterWallet, getterWalletTransaction, getterTransfer, mock(SaverTransfer.class), getterCampaign,
            getterCustomerProfile, userRepository, currentUserService, new CommissionProperties(),
            mock(ReferralRewardService.class), new TopUpAddresses(mock(JdbcTemplate.class), TRON));

    private final User customer = User.builder().id(1L).username("customer@traffic.ru").name("Заказчик").role(Role.CUSTOMER).build();
    private final User other = User.builder().id(3L).username("other@traffic.ru").name("Другой").role(Role.CUSTOMER).build();
    private final Wallet wallet = Wallet.builder().id(10L).user(customer).balanceKopecks(1_000_00L).build();
    private final Wallet otherWallet = Wallet.builder().id(11L).user(other).balanceKopecks(50_00L).build();

    @BeforeEach
    void setUp() {
        when(saverWalletTransaction.save(any(WalletTransaction.class))).thenAnswer(inv -> inv.getArgument(0));
        when(saverWallet.save(any(Wallet.class))).thenAnswer(inv -> inv.getArgument(0));
        when(getterWallet.getByUserId(1L)).thenReturn(Optional.of(wallet));
        when(getterWallet.getByIdForUpdate(10L)).thenReturn(Optional.of(wallet));
        when(getterCampaign.getByCustomerId(any())).thenReturn(List.of());
        when(getterCustomerProfile.getByUserId(any())).thenReturn(Optional.empty());
        when(userRepository.findById(1L)).thenReturn(Optional.of(customer));
    }

    private WalletTransaction topUp(Wallet owner, String publicId, WalletTransactionStatus status) {
        return WalletTransaction.builder().id((long) publicId.hashCode()).publicId(publicId).wallet(owner)
                .type(WalletTransactionType.TOP_UP).amountKopecks(200_00L).balanceAfterKopecks(owner.balance())
                .status(status).build();
    }

    @Test
    @DisplayName("Финансы: список кошельков заказчиков с бюджетами, потраченным и компанией")
    void customersWithTotals() {
        when(currentUserService.require(Role.FINANCE_MANAGER)).thenReturn(User.builder().id(2L).role(Role.FINANCE_MANAGER).build());
        when(getterWallet.getAllWithUserByRoles(any())).thenReturn(List.of(wallet, otherWallet));
        when(getterCampaign.getTotalsByCustomer()).thenReturn(List.of(new CampaignTotals(1L, 700_00L, null)));
        when(getterCustomerProfile.getAllByUserIds(any())).thenReturn(List.of(
                CustomerProfile.builder().user(other).company("ООО Другой").build()));

        List<WalletDTO> wallets = service.customers();

        assertThat(wallets).hasSize(2);
        WalletDTO first = wallets.get(0);
        assertThat(first.userId()).isEqualTo(1L);
        assertThat(first.balanceKopecks()).isEqualTo(1_000_00L);
        assertThat(first.allocatedKopecks()).isEqualTo(700_00L);
        assertThat(first.spentKopecks()).isZero();
        assertThat(first.customerCompany()).isNull();
        assertThat(first.topUpTronAddress()).isEqualTo(TRON);
        assertThat(first.commissionPercent()).isEqualByComparingTo(BigDecimal.TEN);
        WalletDTO second = wallets.get(1);
        assertThat(second.allocatedKopecks()).isZero();
        assertThat(second.customerCompany()).isEqualTo("ООО Другой");
    }

    @Test
    @DisplayName("Финансы: кошелёк конкретного заказчика суммирует бюджеты его объявлений")
    void customerWallet() {
        when(getterCampaign.getByCustomerId(1L)).thenReturn(List.of(
                Campaign.builder().id(UUID.randomUUID()).budgetKopecks(300_00L).spentKopecks(100_00L).build(),
                Campaign.builder().id(UUID.randomUUID()).build()));

        WalletDTO dto = service.customer(1L);

        verify(currentUserService).require(Role.FINANCE_MANAGER);
        assertThat(dto.allocatedKopecks()).isEqualTo(300_00L);
        assertThat(dto.spentKopecks()).isEqualTo(100_00L);
    }

    @Test
    @DisplayName("Заказчик не найден по пустому id — 404")
    void requireCustomerNullId() {
        assertThatThrownBy(() -> service.requireCustomer(null))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getReason()).isEqualTo("Заказчик не найден: null");
                });
    }

    @Test
    @DisplayName("Мои операции и карточка операции для финансов")
    void myOperationsAndFinanceDetail() {
        when(currentUserService.require(Role.CUSTOMER)).thenReturn(customer);
        WalletTransaction mine = topUp(wallet, "TOPUP001", WalletTransactionStatus.PENDING);
        when(getterWalletTransaction.getByWalletId(10L)).thenReturn(List.of(mine));
        when(getterWalletTransaction.getByPublicIdWithDetails("TOPUP001")).thenReturn(Optional.of(mine));
        when(getterWalletTransaction.getByPublicIdWithDetails("MISSING1")).thenReturn(Optional.empty());

        List<OperationRowDTO> rows = service.myOperations();
        assertThat(rows).extracting(OperationRowDTO::publicId).containsExactly("TOPUP001");

        assertThat(service.operation("TOPUP001").transaction().publicId()).isEqualTo("TOPUP001");
        assertThatThrownBy(() -> service.operation("MISSING1"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getReason()).isEqualTo("Операция не найдена: MISSING1"));
    }

    @Test
    @DisplayName("Подтверждение вывода без перевода — 404")
    void confirmWithoutTransfer() {
        when(currentUserService.require(Role.CUSTOMER)).thenReturn(customer);
        WalletTransaction withdrawal = WalletTransaction.builder().id(7L).publicId("WD000007").wallet(wallet)
                .type(WalletTransactionType.WITHDRAWAL).amountKopecks(-500_00L).status(WalletTransactionStatus.SENT).build();
        when(getterWalletTransaction.getByPublicIdForUpdate("WD000007")).thenReturn(Optional.of(withdrawal));
        when(getterTransfer.getByTransactionId(7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.confirm("WD000007"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getReason()).isEqualTo("Перевод не найден для операции WD000007");
                });
        assertThat(withdrawal.getStatus()).isEqualTo(WalletTransactionStatus.SENT);
    }

    @Test
    @DisplayName("Кошелёк заводится при первом обращении; не завёлся — понятная ошибка")
    void walletCreatedLazily() {
        User fresh = User.builder().id(5L).build();
        Wallet created = Wallet.builder().id(50L).user(fresh).balanceKopecks(0L).build();
        when(getterWallet.getByUserId(5L)).thenReturn(Optional.empty(), Optional.of(created));
        when(getterWallet.getByUserIdForUpdate(5L)).thenReturn(Optional.empty(), Optional.of(created));

        assertThat(ledger.walletOf(fresh)).isSameAs(created);
        assertThat(ledger.lockWallet(fresh)).isSameAs(created);
        verify(saverWallet, org.mockito.Mockito.times(2)).createIfAbsent(5L);

        User broken = User.builder().id(6L).build();
        when(getterWallet.getByUserId(6L)).thenReturn(Optional.empty());
        when(getterWallet.getByUserIdForUpdate(6L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> ledger.walletOf(broken)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Кошелёк пользователя 6 не создался");
        assertThatThrownBy(() -> ledger.lockWallet(broken)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Отмена проведённого пополнения возвращает баланс и закрывает операцию")
    void restoreRollsBackBalance() {
        WalletTransaction done = topUp(wallet, "TOPUP002", WalletTransactionStatus.DONE);

        ledger.restore(done, WalletTransactionStatus.CANCELLED);

        assertThat(wallet.balance()).isEqualTo(800_00L);
        assertThat(done.getStatus()).isEqualTo(WalletTransactionStatus.CANCELLED);
        verify(saverWallet).save(wallet);
    }

    @Test
    @DisplayName("Отмена невозможна: операция уже закрыта, деньги распределены или кошелька нет")
    void restoreRefusals() {
        WalletTransaction closed = topUp(wallet, "TOPUP003", WalletTransactionStatus.REJECTED);
        assertThatThrownBy(() -> ledger.restore(closed, WalletTransactionStatus.CANCELLED))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getReason()).isEqualTo("Операция уже закрыта: отклонена");
                });

        wallet.setBalanceKopecks(150_00L);
        WalletTransaction spent = topUp(wallet, "TOPUP004", WalletTransactionStatus.DONE);
        assertThatThrownBy(() -> ledger.restore(spent, WalletTransactionStatus.CANCELLED))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getReason())
                        .isEqualTo("Нельзя отменить: деньги уже распределены, свободно 150 $, а вернуть нужно 200 $"));
        assertThat(wallet.balance()).isEqualTo(150_00L);

        WalletTransaction orphan = topUp(otherWallet, "TOPUP005", WalletTransactionStatus.DONE);
        when(getterWallet.getByIdForUpdate(11L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> ledger.restore(orphan, WalletTransactionStatus.CANCELLED))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getReason()).isEqualTo("Кошелёк не найден для операции TOPUP005");
                });
        verify(saverWallet, never()).save(any());
    }
}
