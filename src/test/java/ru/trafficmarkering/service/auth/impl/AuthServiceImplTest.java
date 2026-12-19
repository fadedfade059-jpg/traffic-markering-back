package ru.trafficmarkering.service.auth.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.CabinetTabDTO;
import ru.trafficmarkering.dto.CurrentUserDTO;
import ru.trafficmarkering.dto.auth.AuthResponseDTO;
import ru.trafficmarkering.dto.auth.RegisterRequestDTO;
import ru.trafficmarkering.model.LoginCode;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.partner.Partner;
import ru.trafficmarkering.repository.LoginCodeStore;
import ru.trafficmarkering.repository.TrafficRegistrationStore;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.auth.JwtTokenService;
import ru.trafficmarkering.service.email.EmailService;
import ru.trafficmarkering.service.partner.PartnerService;
import ru.trafficmarkering.service.user.AccountProvisioningService;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthServiceImplTest {

    private static final String EMAIL = "creator@traffic.ru";

    private UserRepository userRepository;
    private LoginCodeStore loginCodeStore;
    private EmailService emailService;
    private JwtTokenService jwtTokenService;
    private CurrentUserService currentUserService;
    private AccountProvisioningService accountProvisioningService;
    private PartnerService partnerService;
    private AuthServiceImpl authService;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        loginCodeStore = mock(LoginCodeStore.class);
        emailService = mock(EmailService.class);
        jwtTokenService = mock(JwtTokenService.class);
        currentUserService = mock(CurrentUserService.class);
        accountProvisioningService = mock(AccountProvisioningService.class);
        partnerService = mock(PartnerService.class);
        authService = new AuthServiceImpl(userRepository, loginCodeStore, emailService, jwtTokenService,
                currentUserService, accountProvisioningService, partnerService,
                mock(ru.trafficmarkering.service.storage.FileStorage.class), mock(TrafficRegistrationStore.class));
        when(partnerService.findByCode(any())).thenReturn(Optional.empty());
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(loginCodeStore.save(any(LoginCode.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private static User verifiedUser(Role role) {
        return User.builder().id(1L).username(EMAIL).name("Аня").role(role).verifiedAt(Instant.now()).build();
    }

    private static LoginCode freshCode(String code) {
        return LoginCode.builder()
                .email(EMAIL)
                .code(code)
                .expiresAt(Instant.now().plus(Duration.ofMinutes(10)))
                .createdAt(Instant.now())
                .build();
    }

    @Test
    void requestCodeSendsSixDigitCodeToKnownUser() {
        when(userRepository.existsByUsername(EMAIL)).thenReturn(true);
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        authService.requestCode("  Creator@Traffic.RU ");

        ArgumentCaptor<LoginCode> saved = ArgumentCaptor.forClass(LoginCode.class);
        verify(loginCodeStore).invalidateAll(EMAIL);
        verify(loginCodeStore).save(saved.capture());
        assertThat(saved.getValue().getCode()).matches("\\d{6}");
        assertThat(saved.getValue().getEmail()).isEqualTo(EMAIL);
        verify(emailService).sendEmail(eq(EMAIL), eq("Код для входа: " + saved.getValue().getCode()), anyString());
    }

    @Test
    void requestCodeRejectsUnknownEmail() {
        when(userRepository.existsByUsername(EMAIL)).thenReturn(false);

        assertThatThrownBy(() -> authService.requestCode(EMAIL))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        verify(emailService, never()).sendEmail(anyString(), anyString(), anyString());
    }

    @Test
    void requestCodeRespectsResendCooldown() {
        when(userRepository.existsByUsername(EMAIL)).thenReturn(true);
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.of(freshCode("123456")));

        assertThatThrownBy(() -> authService.requestCode(EMAIL))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        verify(emailService, never()).sendEmail(anyString(), anyString(), anyString());
    }

    @Test
    void verifyReturnsTokenAndMarksCodeUsed() {
        LoginCode code = freshCode("123456");
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.of(code));
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.of(verifiedUser(Role.CREATOR)));
        when(jwtTokenService.createToken(EMAIL, Role.CREATOR, "Аня")).thenReturn("jwt");

        AuthResponseDTO response = authService.verify(EMAIL, " 123456 ");

        assertThat(response.token()).isEqualTo("jwt");
        assertThat(response.role()).isEqualTo("CREATOR");
        assertThat(response.email()).isEqualTo(EMAIL);
        assertThat(response.name()).isEqualTo("Аня");
        assertThat(code.getUsed()).isTrue();
    }

    @Test
    void verifyCountsWrongAttemptsAndBlocksAfterLimit() {
        LoginCode code = freshCode("123456");
        code.setAttempts(LoginCode.MAX_ATTEMPTS - 1);
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.of(code));

        assertThatThrownBy(() -> authService.verify(EMAIL, "000000"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Неверный код");
        assertThat(code.getAttempts()).isEqualTo(LoginCode.MAX_ATTEMPTS);

        assertThatThrownBy(() -> authService.verify(EMAIL, "123456"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Слишком много попыток");
        assertThat(code.getUsed()).isFalse();
    }

    @Test
    void verifyRejectsExpiredCode() {
        LoginCode code = freshCode("123456");
        code.setExpiresAt(Instant.now().minusSeconds(1));
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.of(code));

        assertThatThrownBy(() -> authService.verify(EMAIL, "123456"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Код истёк");
    }

    @Test
    void verifyMarksFreshlyRegisteredUserAsVerified() {
        User user = User.builder().id(1L).username(EMAIL).name("Аня").role(Role.CUSTOMER).build();
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.of(freshCode("123456")));
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.of(user));
        when(jwtTokenService.createToken(EMAIL, Role.CUSTOMER, "Аня")).thenReturn("jwt");

        authService.verify(EMAIL, "123456");

        assertThat(user.getVerifiedAt()).isNotNull();
        verify(userRepository).save(user);
    }

    @Test
    void registerCreatesUserWithProfileAndSendsCode() {
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.empty());
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        authService.register(RegisterRequestDTO.builder().email(EMAIL).name(" Аня ").role(Role.CREATOR).build());

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        assertThat(saved.getValue().getUsername()).isEqualTo(EMAIL);
        assertThat(saved.getValue().getName()).isEqualTo("Аня");
        assertThat(saved.getValue().getVerifiedAt()).isNull();
        verify(accountProvisioningService).provision(saved.getValue());
        verify(emailService).sendEmail(eq(EMAIL), anyString(), anyString());
    }

    @Test
    void registerRemembersPartnerWhoInvitedCustomer() {
        Partner partner = Partner.builder().id(5L).code("K7Q2M9XA").build();
        when(partnerService.findByCode(" k7q2m9xa ")).thenReturn(Optional.of(partner));
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.empty());
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        UUID eventId = UUID.randomUUID();
        authService.register(RegisterRequestDTO.builder().email(EMAIL).name("Аня").role(Role.CUSTOMER)
                .referralCode(" k7q2m9xa ").trafficEventId(eventId.toString()).build());

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        assertThat(saved.getValue().getReferredBy()).isSameAs(partner);
        assertThat(saved.getValue().getReferredRole()).isEqualTo(Role.CUSTOMER);
        assertThat(saved.getValue().getPendingTrafficEventId()).isEqualTo(eventId);
    }

    @Test
    void registerRemembersPartnerWhoInvitedCreator() {
        Partner partner = Partner.builder().id(5L).code("K7Q2M9XA").build();
        when(partnerService.findByCode("K7Q2M9XA")).thenReturn(Optional.of(partner));
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.empty());
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        authService.register(RegisterRequestDTO.builder().email(EMAIL).name("Аня").role(Role.CREATOR)
                .referralCode("K7Q2M9XA").build());

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        assertThat(saved.getValue().getReferredBy()).isSameAs(partner);
        assertThat(saved.getValue().getReferredRole()).isEqualTo(Role.CREATOR);
    }

    @Test
    void registerWithUnknownInvitationStillCreatesCustomer() {
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.empty());
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        authService.register(RegisterRequestDTO.builder().email(EMAIL).name("Аня").role(Role.CUSTOMER)
                .referralCode("NOPE").build());

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        assertThat(saved.getValue().getReferredBy()).isNull();
        assertThat(saved.getValue().getReferredRole()).isNull();
        verify(emailService).sendEmail(eq(EMAIL), anyString(), anyString());
    }

    @Test
    void registerRejectsStaffEmailEvenIfUnverified() {
        User staff = User.builder().id(7L).username(EMAIL).name("Финансист").role(Role.FINANCE_MANAGER).build();
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.of(staff));

        assertThatThrownBy(() -> authService.register(
                RegisterRequestDTO.builder().email(EMAIL).name("Аня").role(Role.CUSTOMER).build()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(staff.getRole()).isEqualTo(Role.FINANCE_MANAGER);
        verify(emailService, never()).sendEmail(anyString(), anyString(), anyString());
    }

    @Test
    void registerRejectsVerifiedEmail() {
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.of(verifiedUser(Role.CUSTOMER)));

        assertThatThrownBy(() -> authService.register(
                RegisterRequestDTO.builder().email(EMAIL).name("Аня").role(Role.CREATOR).build()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        verify(emailService, never()).sendEmail(anyString(), anyString(), anyString());
    }

    @Test
    void registerOverwritesUnverifiedUser() {
        User stale = User.builder().id(1L).username(EMAIL).name("Кто-то").role(Role.CUSTOMER).build();
        when(userRepository.findForRegistration(EMAIL)).thenReturn(Optional.of(stale));
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        authService.register(RegisterRequestDTO.builder().email(EMAIL).name("Аня").role(Role.CREATOR).build());

        assertThat(stale.getName()).isEqualTo("Аня");
        assertThat(stale.getRole()).isEqualTo(Role.CREATOR);
        verify(emailService).sendEmail(eq(EMAIL), anyString(), anyString());
    }

    @Test
    void meReturnsTabsOfUserRoleInMenuOrder() {
        when(currentUserService.require()).thenReturn(verifiedUser(Role.CUSTOMER));

        CurrentUserDTO me = authService.me();

        assertThat(me.role()).isEqualTo("CUSTOMER");
        assertThat(me.tabs()).extracting(CabinetTabDTO::key)
                .containsExactly("OVERVIEW", "CAMPAIGNS", "WALLET", "REFERRAL", "RATING", "PROFILE");
        assertThat(me.tabs().get(0).path()).isEqualTo("/app");
        assertThat(me.tabs().get(0).exact()).isTrue();
        assertThat(me.tabs().get(1).label()).isEqualTo("Мои кампании");
        assertThat(me.tabs().get(1).shortLabel()).isEqualTo("Кампании");
        assertThat(me.tabs().get(1).icon()).isEqualTo("briefcase");
    }

    @Test
    void creatorCanFindPartnerProgramBeforeActivation() {
        when(currentUserService.require()).thenReturn(verifiedUser(Role.CREATOR));
        CurrentUserDTO me = authService.me();
        assertThat(me.tabs()).extracting(CabinetTabDTO::key)
                .containsExactly("OVERVIEW", "BOARD", "APPLICATIONS", "EARNINGS", "REFERRAL", "STUDIO", "RATING", "PROFILE");
        assertThat(me.tabs().get(4).path()).isEqualTo("/app/referral");
        assertThat(me.tabs().get(4).label()).isEqualTo("Партнёрская программа");
    }

    @Test
    void staffSeePartnerTabBeforeActivationWithoutMovingTheirQuickLinks() {
        for (Role role : new Role[]{Role.ADMIN, Role.SUPER_ADMIN}) {
            when(currentUserService.require()).thenReturn(verifiedUser(role));
            assertThat(authService.me().tabs()).extracting(CabinetTabDTO::key)
                    .containsOnlyOnce("REFERRAL")
                    .startsWith("OVERVIEW", "DASHBOARD", role == Role.ADMIN ? "BOARD" : "CAMPAIGNS",
                            role == Role.ADMIN ? "CAMPAIGNS" : "CUSTOMER_WALLETS");
        }
    }

    @Test
    void registerRejectsAdminRole() {
        assertThatThrownBy(() -> authService.register(
                RegisterRequestDTO.builder().email(EMAIL).name("Аня").role(Role.ADMIN).build()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void telegramAccountAddsFreeEmailByCode() {
        User tgUser = User.builder().id(5L).username("tg:555").name("Аня").role(Role.CREATOR).build();
        when(currentUserService.require()).thenReturn(tgUser);
        when(userRepository.existsByUsername(EMAIL)).thenReturn(false);
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        authService.requestEmailLink(" Creator@Traffic.ru ");

        verify(emailService).sendEmail(eq(EMAIL), anyString(), anyString());

        LoginCode code = freshCode("654321");
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.of(code));
        when(jwtTokenService.createToken(EMAIL, Role.CREATOR, "Аня")).thenReturn("jwt-email");

        AuthResponseDTO response = authService.confirmEmailLink(EMAIL, " 654321 ");

        assertThat(tgUser.getUsername()).isEqualTo(EMAIL);
        assertThat(code.getUsed()).isTrue();
        assertThat(response.token()).isEqualTo("jwt-email");
        assertThat(response.email()).isEqualTo(EMAIL);
        verify(userRepository).save(tgUser);
    }

    @Test
    void emailLinkRejectsAccountThatAlreadyHasEmail() {
        when(currentUserService.require()).thenReturn(verifiedUser(Role.CREATOR));

        assertThatThrownBy(() -> authService.requestEmailLink("new@traffic.ru"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getReason()).isEqualTo("У этой учётки уже есть почта.");
                });
        verify(emailService, never()).sendEmail(anyString(), anyString(), anyString());
    }

    @Test
    void emailLinkRejectsTakenOrTelegramLikeEmail() {
        User tgUser = User.builder().id(5L).username("tg:555").name("Аня").role(Role.CREATOR).build();
        when(currentUserService.require()).thenReturn(tgUser);
        when(userRepository.existsByUsername(EMAIL)).thenReturn(true);

        assertThatThrownBy(() -> authService.confirmEmailLink(EMAIL, "123456"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getReason()).startsWith("Эта почта уже зарегистрирована в Offer");
                });
        assertThatThrownBy(() -> authService.requestEmailLink("tg:777"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(tgUser.getUsername()).isEqualTo("tg:555");
        verify(loginCodeStore, never()).getLatestActive(anyString());
    }

    @Test
    void confirmEmailLinkWithNullCodeIsWrongCode() {
        User tgUser = User.builder().id(5L).username("tg:555").name("Аня").role(Role.CREATOR).build();
        when(currentUserService.require()).thenReturn(tgUser);
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.of(freshCode("123456")));

        assertThatThrownBy(() -> authService.confirmEmailLink(EMAIL, null))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getReason()).isEqualTo("Неверный код. Проверьте письмо."));
        assertThat(tgUser.getUsername()).isEqualTo("tg:555");
    }

    @Test
    void verifyWithoutActiveCodeAsksForNewOne() {
        when(loginCodeStore.getLatestActive(EMAIL)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.verify(EMAIL, null))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getReason()).isEqualTo("Код не найден. Запросите новый."));
    }
}
