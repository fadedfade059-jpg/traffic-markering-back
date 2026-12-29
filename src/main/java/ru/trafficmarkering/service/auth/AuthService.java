package ru.trafficmarkering.service.auth;

import ru.trafficmarkering.dto.CurrentUserDTO;
import ru.trafficmarkering.dto.auth.AuthResponseDTO;
import ru.trafficmarkering.dto.auth.RegisterRequestDTO;

public interface AuthService {

    void register(RegisterRequestDTO request);

    void requestCode(String email);

    AuthResponseDTO verify(String email, String code);

    AuthResponseDTO verify(String email, String code, String trafficEventId, boolean trafficDeclined);

    CurrentUserDTO me();

    /** Код на почту, которую добавляют к учётке, заведённой через Telegram */
    void requestEmailLink(String email);

    /** Подтверждает почту: она становится логином учётки. Ответ — новый токен */
    AuthResponseDTO confirmEmailLink(String email, String code);
}
