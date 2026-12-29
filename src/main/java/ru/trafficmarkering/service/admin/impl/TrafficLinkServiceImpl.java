package ru.trafficmarkering.service.admin.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.admin.TrafficLinkDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.GetterTrafficLinks;
import ru.trafficmarkering.repository.SaverTrafficLinks;
import ru.trafficmarkering.service.admin.AnalyticsPeriod;
import ru.trafficmarkering.service.admin.TrafficLinkService;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.social.SocialIntegration;

import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
class TrafficLinkServiceImpl implements TrafficLinkService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{16}");

    private final CurrentUserService currentUser;
    private final GetterTrafficLinks links;
    private final SaverTrafficLinks writer;
    private final SocialIntegration integration;

    @Override
    @Transactional(readOnly = true)
    public List<TrafficLinkDTO> list(Integer days) {
        currentUser.require(Role.ADMIN);
        return links.list(AnalyticsPeriod.start(days, Instant.now()), integration.linkMethod());
    }

    @Override
    @Transactional
    public TrafficLinkDTO create(String name) {
        currentUser.require(Role.ADMIN);
        String display = Normalizer.normalize(name == null ? "" : name, Normalizer.Form.NFC)
                .replaceAll("(?U)\\s+", " ").strip();
        if (display.isBlank() || display.length() > 100 || display.codePoints().anyMatch(Character::isISOControl)
                || display.codePoints().allMatch(c -> c == ' ' || Character.getType(c) == Character.FORMAT)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Введите название источника от 1 до 100 символов");
        }
        byte[] bytes = new byte[12];
        RANDOM.nextBytes(bytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant createdAt = writer.create(code, display, display.toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "Ссылка с таким названием уже есть. Выберите другое название"));
        return new TrafficLinkDTO(code, display, true, createdAt, 0, 0, TrafficLinkDTO.TrafficFunnel.EMPTY, null);
    }

    @Override
    @Transactional
    public void setEnabled(String code, boolean enabled) {
        currentUser.require(Role.ADMIN);
        if (!CODE.matcher(code).matches() || !writer.setEnabled(code, enabled)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ссылка не найдена");
        }
    }

    @Override
    public boolean recordVisit(String code, UUID eventId) {
        return CODE.matcher(code).matches() && writer.recordVisit(code, eventId);
    }

    @Override
    public boolean acceptBrowserVisit(String code, UUID eventId) {
        // Если ответ потерялся, проверяем ровно ту же пару. Для бота по-прежнему важен факт новой записи.
        return CODE.matcher(code).matches() && (writer.recordVisit(code, eventId) || links.hasRecentVisit(code, eventId));
    }

    @Override
    public long countVisits(Instant fromInclusive, Instant toExclusive) {
        return links.countVisits(fromInclusive, toExclusive);
    }
}
