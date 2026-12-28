package ru.trafficmarkering.service.partner;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.trafficmarkering.dto.wallet.MoneyFlowDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReferralFundingTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ReferralFunding funding = new ReferralFunding(db);
    private final User creator = User.builder().id(10L).role(Role.CREATOR).build();
    private final Wallet wallet = Wallet.builder().id(11L).user(creator).build();
    private final WalletTransaction source = WalletTransaction.builder().id(12L).wallet(wallet)
            .type(WalletTransactionType.PAYOUT).amountKopecks(-10_000L)
            .status(WalletTransactionStatus.CONFIRMED).build();
    private final Transfer transfer = Transfer.builder().transaction(source)
            .commissionKopecks(1_000L).networkFeeKopecks(550L).build();

    @Test
    void creatorCommissionExcludesNetworkAndBonusMoneyAndRoundsDown() {
        when(db.queryForObject(anyString(), eq(Long.class), eq(true), eq(false), eq(12L), eq(11L)))
                .thenReturn(8_009L, 10_000L, 0L, (Long) null);
        assertThat(funding.eligibleCommission(source, transfer)).isEqualTo(800L);
        assertThat(funding.eligibleCommission(source, transfer)).isEqualTo(1_000L);
        assertThat(funding.eligibleCommission(source, transfer)).isZero();
        assertThat(funding.eligibleCommission(source, transfer)).isZero();
    }

    @Test
    void neverPaysOnSentOperationsTrialsOrTheRewardItself() {
        source.setStatus(WalletTransactionStatus.SENT);
        assertThat(funding.eligibleCommission(source, transfer)).isZero();
        source.setStatus(WalletTransactionStatus.CONFIRMED);
        transfer.setTrial(true);
        assertThat(funding.eligibleCommission(source, transfer)).isZero();
        transfer.setTrial(false);
        source.setType(WalletTransactionType.REFERRAL_REWARD);
        assertThat(funding.eligibleCommission(source, transfer)).isZero();
        assertThat(MoneyFlowDTO.of(source, null).destination().kind()).isEqualTo("CREATOR_WALLET");
        creator.setRole(Role.CUSTOMER);
        assertThat(MoneyFlowDTO.of(source, null).destination().kind()).isEqualTo("CUSTOMER_WALLET");
        verifyNoInteractions(db);
    }
}
