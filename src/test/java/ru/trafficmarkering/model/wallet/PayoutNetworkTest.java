package ru.trafficmarkering.model.wallet;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.trafficmarkering.model.wallet.PayoutNetwork.BEP20;
import static ru.trafficmarkering.model.wallet.PayoutNetwork.TON;
import static ru.trafficmarkering.model.wallet.PayoutNetwork.TRC20;

class PayoutNetworkTest {

    @Test
    void tronRequiresBase58CheckAndNonzeroAccount() {
        assertThat(TRC20.validAddress("TJRabPrwbZy45sbavfcjinPJC18kjpRTv8")).isTrue();
        assertThat(TRC20.validAddress("TJRabPrwbZy45sbavfcjinPJC18kjpRTv9")).isFalse();
        assertThat(TRC20.validAddress("TJRabPrwbZy45sbavfcjinPJC18kjpRTv0")).isFalse();
        assertThat(TRC20.validAddress("T9yD14Nj9j7xAB4dbGeiX9h8unkKHxuWwb")).isFalse();
        assertThat(TRC20.validAddress(null)).isFalse();
    }

    @Test
    void bep20ChecksMixedCaseAgainstEip55() {
        assertThat(BEP20.validAddress("0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed")).isTrue();
        assertThat(BEP20.validAddress("0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAeD")).isFalse();
        assertThat(BEP20.validAddress("0xde709f2102306220921060314715629080e2fb77")).isTrue();
        assertThat(BEP20.validAddress("0x52908400098527886E0F7030069857D2E4169EE7")).isTrue();
        assertThat(BEP20.validAddress("0x" + "0".repeat(40))).isFalse();
        assertThat(BEP20.validAddress("0x" + "f".repeat(39))).isFalse();
    }

    @Test
    void tonOnlyAcceptsMainnetFriendlyBasechainAddressesWithValidChecksum() {
        assertThat(TON.validAddress("EQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff-W72r5gqPrHF")).isTrue();
        assertThat(TON.validAddress("UQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff+W72r5gqPuwA")).isTrue();
        assertThat(TON.validAddress("EQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff-W72r5gqPrHG")).isFalse();
        assertThat(TON.validAddress("kQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff-W72r5gqPgpP")).isFalse();
        assertThat(TON.validAddress("EQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAM9c")).isFalse();
        assertThat(TON.validAddress("0:" + "f".repeat(64))).isFalse();
    }

    @Test
    void oldPayoutsKeepTheirOriginalNetAndCustomerTransfersNeverDeductANetworkFee() {
        WalletTransaction tx = WalletTransaction.builder().type(WalletTransactionType.PAYOUT).amountKopecks(-10_000L).build();
        Transfer historical = Transfer.builder().transaction(tx).commissionKopecks(1_000L).build();
        assertThat(historical.getNetwork()).isEqualTo(TRC20);
        assertThat(historical.getNetworkFeeKopecks()).isZero();
        assertThat(historical.transferKopecks()).isEqualTo(9_000L);

        Transfer other = Transfer.builder().transaction(tx).commissionKopecks(1_000L).networkFeeKopecks(550L).build();
        tx.setType(WalletTransactionType.WITHDRAWAL);
        assertThat(other.transferKopecks()).isEqualTo(9_000L);
        tx.setType(WalletTransactionType.TOP_UP);
        assertThat(other.transferKopecks()).isEqualTo(11_000L);
    }
}
