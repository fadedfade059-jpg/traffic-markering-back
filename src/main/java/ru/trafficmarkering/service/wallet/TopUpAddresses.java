package ru.trafficmarkering.service.wallet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.trafficmarkering.model.wallet.Transfer;

/** До первой смены сохраняем прежний источник реквизитов. Данные из БД не кэшируются. */
@Component
public class TopUpAddresses {
    private final JdbcTemplate db;
    private final String initial;

    public TopUpAddresses(JdbcTemplate db, @Value("${wallet.top-up-tron-address:}") String configured) {
        this.db = db;
        this.initial = configured == null || configured.isBlank() ? null : configured.trim();
        if (initial != null && !Transfer.isTronAddress(initial)) {
            throw new IllegalStateException("TOP_UP_TRON_ADDRESS должен быть адресом TRON");
        }
    }

    public String current() {
        return resolve(db.queryForObject("SELECT address FROM top_up_address WHERE singleton", String.class));
    }

    /** Смена реквизитов дождётся фиксации уже создаваемых заявок. Чтения друг друга не блокируют. */
    public String forNewRequest() {
        return resolve(db.queryForObject("SELECT address FROM top_up_address WHERE singleton FOR SHARE", String.class));
    }

    public String resolve(String stored) {
        return stored == null ? initial : stored;
    }
}
