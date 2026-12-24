package ru.trafficmarkering.service.wallet.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.wallet.AdminCreditRequestDTO;
import ru.trafficmarkering.dto.wallet.OperationDetailDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;
import ru.trafficmarkering.repository.GetterTransfer;
import ru.trafficmarkering.repository.GetterWallet;
import ru.trafficmarkering.repository.GetterWalletTransaction;
import ru.trafficmarkering.repository.SaverTransfer;
import ru.trafficmarkering.repository.SaverWallet;
import ru.trafficmarkering.repository.SaverWalletTransaction;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.storage.FileStorage;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminCreditServiceImplTest {

    private final GetterWallet getterWallet = mock(GetterWallet.class);
    private final SaverWallet saverWallet = mock(SaverWallet.class);
    private final GetterWalletTransaction getterWalletTransaction = mock(GetterWalletTransaction.class);
    private final SaverWalletTransaction saverWalletTransaction = mock(SaverWalletTransaction.class);
    private final GetterTransfer getterTransfer = mock(GetterTransfer.class);
    private final SaverTransfer saverTransfer = mock(SaverTransfer.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final CurrentUserService currentUserService = mock(CurrentUserService.class);

    private final User admin = User.builder().id(1L).username("boss@traffic.ru").name("Босс").role(Role.SUPER_ADMIN).build();
    private final User creator = User.builder().id(2L).username("creator@traffic.ru").name("Креатор").role(Role.CREATOR).build();
    private final User finance = User.builder().id(3L).username("money@traffic.ru").name("Финансист").role(Role.FINANCE_MANAGER).build();
    private final Wallet wallet = Wallet.builder().id(20L).user(creator).balanceKopecks(100_00L).build();

    private final AdminCreditServiceImpl service = new AdminCreditServiceImpl(
            WalletLedgerTestSupport.ledger(getterWallet, saverWallet, getterWalletTransaction, saverWalletTransaction),
            new OperationReaderImpl(getterTransfer, mock(FileStorage.class)),
            userRepository, currentUserService, getterTransfer, saverTransfer);

    @BeforeEach
    void setUp() {
        when(currentUserService.require(Role.SUPER_ADMIN)).thenReturn(admin);
        when(saverWallet.save(any(Wallet.class))).thenAnswer(inv -> inv.getArgument(0));
        when(saverWalletTransaction.save(any(WalletTransaction.class))).thenAnswer(inv -> inv.getArgument(0));
        when(saverTransfer.save(any(Transfer.class))).thenAnswer(inv -> inv.getArgument(0));
        when(getterTransfer.getCreditedByTxIdForUpdate(anyString())).thenReturn(List.of());
        when(getterWallet.getByUserIdForUpdate(2L)).thenReturn(Optional.of(wallet));
        when(userRepository.findById(2L)).thenReturn(Optional.of(creator));
        when(userRepository.findById(3L)).thenReturn(Optional.of(finance));
    }

    private static AdminCreditRequestDTO request(long kopecks, String txId, String comment, List<String> proofKeys) {
        return AdminCreditRequestDTO.builder().amountKopecks(kopecks).txId(txId).comment(comment).proofKeys(proofKeys).build();
    }

    @Test
    void creditsWalletWithTransferWithoutCommission() {
        OperationDetailDTO detail = service.credit(2L,
                request(5_000_00L, "  tx-42  ", "  ", List.of(" transfer-proofs/a.png ")));

        assertThat(wallet.balance()).isEqualTo(5_100_00L);
        ArgumentCaptor<WalletTransaction> saved = ArgumentCaptor.forClass(WalletTransaction.class);
        verify(saverWalletTransaction).save(saved.capture());
        WalletTransaction transaction = saved.getValue();
        assertThat(transaction.getType()).isEqualTo(WalletTransactionType.ADMIN_CREDIT);
        assertThat(transaction.getStatus()).isEqualTo(WalletTransactionStatus.DONE);
        assertThat(transaction.getAmountKopecks()).isEqualTo(5_000_00L);
        assertThat(transaction.getActor()).isSameAs(admin);
        assertThat(transaction.getComment()).isEqualTo(AdminCreditServiceImpl.DEFAULT_COMMENT);

        ArgumentCaptor<Transfer> transfer = ArgumentCaptor.forClass(Transfer.class);
        verify(saverTransfer).save(transfer.capture());
        assertThat(transfer.getValue().getTransaction()).isSameAs(transaction);
        assertThat(transfer.getValue().getTxId()).isEqualTo("tx-42");
        assertThat(transfer.getValue().getProofKeys()).containsExactly("transfer-proofs/a.png");
        assertThat(transfer.getValue().commission()).isZero();
        assertThat(transfer.getValue().getProcessedBy()).isSameAs(admin);
        assertThat(transfer.getValue().getConfirmedAt()).isNotNull();

        assertThat(detail.transfer().txId()).isEqualTo("tx-42");
        assertThat(detail.transfer().transferKopecks()).isEqualTo(5_000_00L);
        assertThat(detail.transaction().source().kind()).isEqualTo("ADMIN");
        assertThat(detail.transaction().destination().kind()).isEqualTo("CREATOR_WALLET");
    }

    @Test
    void checksRepeatUnderTransactionLockBeforeTouchingWallet() {
        service.credit(2L, request(100L, "  tx-7  ", null, null));

        // Номер транзакции блокируется и проверяется раньше, чем блокируется кошелёк и пишется проводка
        InOrder order = inOrder(getterTransfer, getterWallet, saverWalletTransaction);
        order.verify(getterTransfer).getCreditedByTxIdForUpdate("tx-7");
        order.verify(getterWallet).getByUserIdForUpdate(2L);
        order.verify(saverWalletTransaction).save(any(WalletTransaction.class));
    }

    @Test
    void refusesWithoutTransactionId() {
        assertThatThrownBy(() -> service.credit(2L, request(100L, "   ", null, null)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("номер транзакции");
        assertThat(wallet.balance()).isEqualTo(100_00L);
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void refusesTransactionCreditedBefore() {
        WalletTransaction earlier = WalletTransaction.builder().publicId("OP-1").type(WalletTransactionType.TOP_UP).build();
        when(getterTransfer.getCreditedByTxIdForUpdate("tx-1"))
                .thenReturn(List.of(Transfer.builder().transaction(earlier).txId("TX-1").build()));

        assertThatThrownBy(() -> service.credit(2L, request(100L, "tx-1", null, null)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("уже зачислена")
                .hasMessageContaining("OP-1");
        assertThat(wallet.balance()).isEqualTo(100_00L);
        verify(saverTransfer, never()).save(any());
    }

    @Test
    void refusesForeignProofKey() {
        assertThatThrownBy(() -> service.credit(2L, request(100L, "tx-2", null, List.of("campaign-photos/x.png"))))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Ключ файла");
        verify(saverWalletTransaction, never()).save(any());
    }

    @Test
    void refusesRoleWithoutWallet() {
        assertThatThrownBy(() -> service.credit(3L, request(100L, "tx-3", null, null)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("менеджер финансов");
    }
}
