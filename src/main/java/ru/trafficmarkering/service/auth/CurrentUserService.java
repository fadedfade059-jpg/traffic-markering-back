package ru.trafficmarkering.service.auth;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;

/**
 * Достаёт из контекста безопасности того, кто пришёл с запросом.
 * Фильтр кладёт в принципал только логин из токена, а сервисам почти всегда
 * нужна сама учётка (id для связей, имя для DTO) — этот поиск и живёт здесь,
 * чтобы не размазывать SecurityContextHolder по всем сервисам.
 */
public interface CurrentUserService {

    /**
     * Текущий пользователь.
     *
     * @throws org.springframework.web.server.ResponseStatusException 401, если запрос анонимный
     *                                                               или учётки из токена уже нет
     */
    User require();

    /**
     * Текущий пользователь с проверкой роли и её подразумеваемых прав.
     *
     * @throws org.springframework.web.server.ResponseStatusException 401 — не авторизован, 403 — не та роль
     */
    User require(Role role);

    default User requirePayoutManager() {
        User user = require();
        if (!user.getRole().canManagePayouts()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Нужны права администратора или финансиста");
        }
        return user;
    }

    /**
     * Есть ли у запроса действующий вход. На публичных ручках так отличают гостя:
     * ему отдаётся урезанная карточка объявления.
     */
    boolean isAuthenticated();
}
