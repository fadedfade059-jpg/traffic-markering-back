package ru.trafficmarkering.controller;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.social.SocialAccountDTO;
import ru.trafficmarkering.dto.social.SocialVerificationRequestDTO;
import ru.trafficmarkering.service.social.SocialAccountService;
import ru.trafficmarkering.service.social.SocialVerificationService;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Возврат с площадки: что бы ни случилось, браузер уходит обратно на фронт, а не видит ошибку бэка */
class SocialAccountControllerTest {

    private final SocialAccountService accounts = mock(SocialAccountService.class);
    private final SocialVerificationService verification = mock(SocialVerificationService.class);
    private final SocialAccountController controller = new SocialAccountController(accounts, verification);

    @Test
    void deniedConsentRedirectsWithoutConnecting() {
        when(accounts.frontRedirect("tiktok", "denied", null)).thenReturn("https://front/denied");

        ResponseEntity<Void> response = controller.callback("tiktok", null, null, "access_denied");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(response.getHeaders().getLocation()).hasToString("https://front/denied");
        verify(accounts, org.mockito.Mockito.never()).connect(any(), any(), any());
    }

    @Test
    void connectedAccountRedirectsWithUsername() {
        SocialAccountDTO dto = new SocialAccountDTO(UUID.randomUUID(), "TIKTOK", "TikTok", "tt-1", "dancer",
                null, null, null, "ACTIVE", null, null, "OAUTH");
        when(accounts.connect("tiktok", "code", "st")).thenReturn(dto);
        when(accounts.frontRedirect("tiktok", "connected", "dancer")).thenReturn("https://front/ok");

        ResponseEntity<Void> response = controller.callback("tiktok", "code", "st", null);

        assertThat(response.getHeaders().getLocation()).hasToString("https://front/ok");
    }

    @Test
    void knownErrorIsPassedToFront() {
        when(accounts.connect("tiktok", "code", "st"))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "Этот аккаунт уже привязан"));
        when(accounts.frontRedirect("tiktok", "error", "Этот аккаунт уже привязан")).thenReturn("https://front/err");

        assertThat(controller.callback("tiktok", "code", "st", null).getHeaders().getLocation())
                .hasToString("https://front/err");
    }

    @Test
    void unexpectedErrorGetsGenericMessage() {
        when(accounts.connect("tiktok", "code", "st")).thenThrow(new IllegalStateException("NPE где-то"));
        when(accounts.frontRedirect("tiktok", "error", "Не удалось привязать аккаунт, попробуйте ещё раз"))
                .thenReturn("https://front/generic");

        assertThat(controller.callback("tiktok", "code", "st", null).getHeaders().getLocation())
                .hasToString("https://front/generic");
    }

    @Test
    void verificationEndpointsDelegateAccountFromBody() {
        controller.startVerification("tiktok", new SocialVerificationRequestDTO("@dancer"));
        controller.confirmVerification("tiktok", new SocialVerificationRequestDTO("@dancer"));

        verify(verification).start("tiktok", "@dancer");
        verify(verification).confirm("tiktok", "@dancer");
    }

    @Test
    void statusErrorWithoutReasonGetsDefaultMessage() {
        ResponseEntity<Map<String, String>> response =
                controller.handleResponseStatus(new ResponseStatusException(HttpStatus.BAD_GATEWAY));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(response.getBody()).containsEntry("message", "Ошибка запроса");
    }
}
