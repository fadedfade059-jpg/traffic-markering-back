package ru.trafficmarkering.service.auth.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.CurrentUserDTO;
import ru.trafficmarkering.dto.auth.AuthResponseDTO;
import ru.trafficmarkering.dto.auth.RegisterRequestDTO;
import ru.trafficmarkering.model.LoginCode;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.repository.LoginCodeStore;
import ru.trafficmarkering.repository.TrafficRegistrationStore;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.auth.AuthService;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.auth.JwtTokenService;
import ru.trafficmarkering.service.auth.telegram.TelegramIdentity;
import ru.trafficmarkering.service.email.EmailService;
import ru.trafficmarkering.service.email.EmailTemplate;
import ru.trafficmarkering.service.partner.PartnerService;
import ru.trafficmarkering.service.user.AccountProvisioningService;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;

@Service
@RequiredArgsConstructor
@Log4j2
class AuthServiceImpl implements AuthService {

    private static final Duration CODE_TTL = Duration.ofMinutes(10);
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(30);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository userRepository;
    private final LoginCodeStore loginCodeStore;
    private final EmailService emailService;
    private final JwtTokenService jwtTokenService;
    private final CurrentUserService currentUserService;
    private final AccountProvisioningService accountProvisioningService;
    private final PartnerService partnerService;
    private final FileStorage fileStorage;
    private final TrafficRegistrationStore registrations;

    @Override
    @Transactional
    public void register(RegisterRequestDTO request) {
        Role role = request.getRole();
        if (role == null || !Role.selfRegistrable().contains(role)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Роль должна быть CUSTOMER (заказчик) или CREATOR (креатор)");
        }
        String email = User.normalizeEmail(request.getEmail());
        String name = request.getName().trim();

        User user = userRepository.findForRegistration(email).orElse(null);
        if (user != null && user.getVerifiedAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Пользователь с такой почтой уже зарегистрирован. Войдите по коду.");
        }
        if (user != null && !Role.selfRegistrable().contains(user.getRole())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Эта почта закреплена за служебной учётной записью. Войдите по коду.");
        }
        if (user == null) {
            user = User.builder().username(email).build();
        }
        user.setName(name);
        user.setRole(role);
        // Пока письмо не подтверждено, форму можно открыть заново, в том числе в другом браузере.
        // Первый клик может ещё записываться. Заменяем уже сохранённую метку только действующей.
        var event = TrafficRegistrationStore.parseEvent(request.getTrafficEventId());
        var pending = user.getPendingTrafficEventId();
        if (request.isTrafficDeclined()) {
            user.setPendingTrafficEventId(null);
        } else if (event != null && !event.equals(pending)
                && (pending == null || registrations.isEligible(event, Instant.now()))) {
            user.setPendingTrafficEventId(event);
        }
        partnerService.findByCode(request.getReferralCode()).ifPresent(user::setReferredBy);
        user.setReferredRole(user.getReferredBy() == null ? null : role);
        User saved = userRepository.save(user);
        accountProvisioningService.provision(saved);

        sendCode(email);
    }

    @Override
    @Transactional
    public void requestCode(String rawEmail) {
        String email = User.normalizeEmail(rawEmail);
        if (!userRepository.existsByUsername(email)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Аккаунт с этой почтой не найден. Зарегистрируйтесь.");
        }
        sendCode(email);
    }

    @Override
    @Transactional
    public AuthResponseDTO verify(String rawEmail, String rawCode) {
        return verify(rawEmail, rawCode, null, false);
    }

    @Override
    @Transactional
    public AuthResponseDTO verify(String rawEmail, String rawCode, String trafficEventId, boolean trafficDeclined) {
        String email = User.normalizeEmail(rawEmail);
        String code = rawCode == null ? "" : rawCode.trim();

        // Тот же порядок блокировок, что при регистрации: сначала пользователь, затем код.
        var existing = userRepository.findForRegistration(email);
        consumeCode(email, code);

        User user = existing
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Аккаунт с этой почтой не найден. Зарегистрируйтесь."));
        if (user.getVerifiedAt() == null) {
            user.setVerifiedAt(Instant.now());
            if (!trafficDeclined) {
                registrations.record(user, TrafficRegistrationStore.parseEvent(trafficEventId),
                        user.getPendingTrafficEventId());
            }
            user.setPendingTrafficEventId(null);
            user = userRepository.save(user);
        }

        return issue(user);
    }

    @Override
    @Transactional
    public void requestEmailLink(String rawEmail) {
        User user = currentUserService.require();
        String email = User.normalizeEmail(rawEmail);
        checkEmailFree(user, email);
        sendCode(email);
    }

    @Override
    @Transactional
    public AuthResponseDTO confirmEmailLink(String rawEmail, String rawCode) {
        User user = currentUserService.require();
        String email = User.normalizeEmail(rawEmail);
        checkEmailFree(user, email);
        consumeCode(email, rawCode == null ? "" : rawCode.trim());
        user.setUsername(email);
        user = userRepository.save(user);
        log.info("К учётке {} добавлена почта, вход теперь и по почте", user.getId());
        return issue(user);
    }

    /** Почту можно добавить только учётке из Telegram и только свободную — иначе две учётки на одну почту */
    private void checkEmailFree(User user, String email) {
        if (!TelegramIdentity.telegramOnly(user)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "У этой учётки уже есть почта.");
        }
        if (email.startsWith(TelegramIdentity.LOGIN_PREFIX) || userRepository.existsByUsername(email)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Эта почта уже зарегистрирована в Offer. Войдите по ней и привяжите Telegram в «Видео-студии».");
        }
    }

    private AuthResponseDTO issue(User user) {
        String token = jwtTokenService.createToken(user.getUsername(), user.getRole(), user.getName());
        return new AuthResponseDTO(token, user.getRole().name(),
                TelegramIdentity.telegramOnly(user) ? null : user.getUsername(), user.getName());
    }

    @Override
    @Transactional(readOnly = true)
    public CurrentUserDTO me() {
        User user = currentUserService.require();
        return CurrentUserDTO.from(user, user.getRole().tabs(), fileStorage.presignedUrl(user.getAvatarKey()));
    }

    private void consumeCode(String email, String code) {
        LoginCode loginCode = loginCodeStore.getLatestActive(email)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Код не найден. Запросите новый."));

        if (loginCode.isExpired()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Код истёк. Запросите новый.");
        }
        if (loginCode.getAttempts() >= LoginCode.MAX_ATTEMPTS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Слишком много попыток. Запросите новый код.");
        }
        if (!loginCode.getCode().equals(code)) {
            loginCode.setAttempts(loginCode.getAttempts() + 1);
            loginCodeStore.save(loginCode);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неверный код. Проверьте письмо.");
        }

        loginCode.setUsed(true);
        loginCodeStore.save(loginCode);
    }

    private void sendCode(String email) {
        var existing = loginCodeStore.getLatestActive(email);
        if (existing.isPresent() && !existing.get().isExpired()
                && existing.get().getCreatedAt() != null
                && existing.get().getCreatedAt().isAfter(Instant.now().minus(RESEND_COOLDOWN))) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Код уже отправлен. Проверьте почту или запросите новый через 30 секунд.");
        }

        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        loginCodeStore.invalidateAll(email);
        loginCodeStore.save(LoginCode.builder()
                .email(email)
                .code(code)
                .expiresAt(Instant.now().plus(CODE_TTL))
                .build());

        emailService.sendEmail(email, "Код для входа: " + code, EmailTemplate.getLoginCodeEmail(code));
        log.info("Код входа отправлен на {}", email);
    }
}
