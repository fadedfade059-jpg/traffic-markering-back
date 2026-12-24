package ru.trafficmarkering.service.promo;

import com.fasterxml.jackson.annotation.JsonFormat;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.service.auth.CurrentUserService;

import java.time.Instant;
import java.util.List;

import static ru.trafficmarkering.service.promo.PromoService.conflict;
import static ru.trafficmarkering.service.promo.PromoService.normalize;

@Service
@RequiredArgsConstructor
public class PromoAdmin {
    private final JdbcTemplate db;
    private final CurrentUserService current;
    public record Create(@NotBlank @Size(max=18) String code, @Size(max=16) String sourceCode,
                         @NotNull Boolean creators, @NotNull Boolean customers,
                         @NotNull @Min(1) @Max(90) Integer days,
                         @NotNull @Min(1) @Max(1000000) Long capKopecks,
                         @Min(1) @Max(1000000) Long customerCapKopecks,
                         @Min(1) @Max(1000000) Integer maxUsers) {}
    public record Item(String code, String sourceCode, boolean creators, boolean customers, int days,
                       long capKopecks, Long customerCapKopecks, Integer maxUsers,
                       boolean paused, @JsonFormat(shape=JsonFormat.Shape.STRING) Instant createdAt, long activations) {}

    private static final String ITEMS="""
            SELECT c.*, (SELECT count(*) FROM promo_activation a WHERE a.code=c.code) AS activations
            FROM promo_code c
            """;
    private static final RowMapper<Item> ITEM=(rs,i)->new Item(rs.getString("code"),rs.getString("source_code"),
            rs.getBoolean("creators"),rs.getBoolean("customers"),rs.getInt("days"),rs.getLong("cap_kopecks"),
            rs.getObject("customer_cap_kopecks",Long.class),rs.getObject("max_users",Integer.class),
            rs.getBoolean("paused"),rs.getTimestamp("created_at").toInstant(),rs.getLong("activations"));

    @Transactional(readOnly=true)
    public List<Item> list() {
        current.require(Role.SUPER_ADMIN);
        return db.query(ITEMS+" ORDER BY c.created_at DESC",ITEM);
    }

    Item item(String key) {
        return db.query(ITEMS+" WHERE c.code=?",ITEM,key).stream().findFirst()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Промокод не найден."));
    }

    @Transactional
    public Item create(Create request) {
        long actor=current.require(Role.SUPER_ADMIN).getId();
        String key=normalize(request.code());
        if (!request.creators()&&!request.customers())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Выберите хотя бы одну аудиторию.");
        String source=request.sourceCode();
        if (source!=null && !Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM traffic_link WHERE code=? AND enabled)",Boolean.class,source)))
            throw conflict("Выберите действующий источник.");
        int n=db.update("""
                INSERT INTO promo_code(code,source_code,creators,customers,days,cap_kopecks,
                    customer_cap_kopecks,max_users,created_by) VALUES (?,?,?,?,?,?,?,?,?)
                ON CONFLICT DO NOTHING
                """,key,source,request.creators(),request.customers(),request.days(),
                request.capKopecks(),request.customerCapKopecks(),request.maxUsers(),actor);
        if(n==0) throw conflict("Промокод с таким названием уже существует.");
        return item(key);
    }

    @Transactional
    public Item pause(String raw,boolean paused) {
        long actor=current.require(Role.SUPER_ADMIN).getId();
        String key=normalize(raw);
        db.update("UPDATE promo_code SET paused=?, updated_by=?,updated_at=clock_timestamp() WHERE code=?",
                paused,actor,key);
        return item(key);
    }

    @Transactional
    public void review(String raw,long id,boolean approve) {
        long actor=current.require(Role.SUPER_ADMIN).getId();
        int updated=db.update("""
                UPDATE promo_review r SET approved=?,decided_by=?,decided_at=clock_timestamp()
                FROM promo_activation a JOIN promo_code c USING(code) JOIN promo_first_access f USING(user_id)
                WHERE r.id=? AND r.approved IS NULL AND r.user_id=a.user_id AND a.code=?
                    AND f.available_at+c.days*interval '24 hours'>clock_timestamp()
                """,approve,actor,id,normalize(raw));
        if(updated!=1) throw conflict("Проверка уже завершена или недоступна.");
    }
}
