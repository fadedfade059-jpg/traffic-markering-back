package ru.trafficmarkering.service.moderation;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static ru.trafficmarkering.model.wallet.PayoutNetwork.*;
import static ru.trafficmarkering.service.moderation.PayoutWalletLinks.destination;

class PayoutWalletLinksTest {
    @Test
    void tokenAndUnitsAreExplicitInEveryWallet() {
        String tron = "TJRabPrwbZy45sbavfcjinPJC18kjpRTv8";
        String bsc = "0xde709f2102306220921060314715629080e2fb77";
        String ton = "UQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff+W72r5gqPuwA";
        assertThat(destination(TRC20, tron, 8450).toString())
                .startsWith("https://link.trustwallet.com/send?asset=c195_tTR7NHq")
                .endsWith("&address=" + tron + "&amount=84.50");
        assertThat(destination(BEP20, bsc, 8700).toString())
                .startsWith("https://link.trustwallet.com/send?asset=c20000714_t0x55d398")
                .endsWith("&address=" + bsc + "&amount=87.00");
        assertThat(destination(TON, ton, 8650).toString())
                .startsWith("https://app.tonkeeper.com/transfer/" + ton.replace('+','-') + "?jetton=EQCxE6")
                .endsWith("&amount=86500000");
        assertThatThrownBy(() -> destination(TRC20, bsc, 10)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> destination(TON, ton, 0)).isInstanceOf(ResponseStatusException.class);
    }
}
