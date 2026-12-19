package ru.trafficmarkering.service.partner.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.dto.partner.PartnerDTO;
import ru.trafficmarkering.dto.partner.PartnerInviteDTO;
import ru.trafficmarkering.dto.partner.PartnerReferralDTO;
import ru.trafficmarkering.dto.partner.PartnerRewardDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.partner.Partner;
import ru.trafficmarkering.model.partner.ReferralReward;
import ru.trafficmarkering.model.profile.CustomerProfile;
import ru.trafficmarkering.repository.GetterCustomerProfile;
import ru.trafficmarkering.repository.GetterPartner;
import ru.trafficmarkering.repository.GetterReferralReward;
import ru.trafficmarkering.repository.SaverPartner;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.partner.PartnerService;
import ru.trafficmarkering.util.PublicIdGenerator;

import ru.trafficmarkering.repository.PartnerProgress;
import ru.trafficmarkering.service.partner.PartnerLevels;
import org.springframework.transaction.annotation.Isolation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Log4j2
class PartnerServiceImpl implements PartnerService {

    private final GetterPartner getterPartner;
    private final SaverPartner saverPartner;
    private final GetterReferralReward getterReferralReward;
    private final GetterCustomerProfile getterCustomerProfile;
    private final UserRepository userRepository;
    private final CurrentUserService currentUserService;
    private final CommissionProperties commissionProperties;
    private final PartnerProgress progress;

    private User account() {
        User user = currentUserService.require();
        if (user.getRole() != Role.CREATOR && !user.getRole().implies(Role.CUSTOMER)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Партнёрская программа недоступна");
        }
        return user;
    }

    private static Role accountRole(User user) {
        return user.getRole() == Role.CREATOR ? Role.CREATOR : Role.CUSTOMER;
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PartnerDTO my() {
        User customer = account();
        return getterPartner.getByUserId(customer.getId())
                .map(this::toDTO)
                .orElseGet(() -> summary(customer, null, List.of(), List.of(), Map.of()));
    }

    @Override
    @Transactional
    public PartnerDTO activate() {
        User customer = account();
        progress.lockAccount(customer.getId());
        Partner partner = getterPartner.getByUserId(customer.getId()).orElseGet(() -> {
            Partner created = saverPartner.save(Partner.builder()
                    .user(customer).ownerRole(accountRole(customer)).legacyCustomerRate(false)
                    .code(PublicIdGenerator.generateUnique(getterPartner::existsByCode))
                    .build());
            log.info("Подключена партнёрская программа для пользователя {}", customer.getId());
            return created;
        });
        return toDTO(partner);
    }

    @Override
    @Transactional(readOnly = true)
    public PartnerInviteDTO invite(String code) {
        Partner partner = findByCode(code)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Приглашение не найдено"));
        User owner = partner.getUser();
        String company = getterCustomerProfile.getByUserId(owner.getId())
                .map(CustomerProfile::getCompany)
                .filter(name -> !name.isBlank())
                .map(String::trim)
                .orElse(null);
        return new PartnerInviteDTO(partner.getCode(), owner.getName(), company);
    }

    @Override
    public Optional<Partner> findByCode(String code) {
        String normalized = Partner.normalizeCode(code);
        if (normalized.isEmpty() || normalized.length() > Partner.CODE_MAX_LENGTH) {
            return Optional.empty();
        }
        return getterPartner.getByCode(normalized);
    }

    @Override
    public boolean isPartner(User user) {
        return (user.getRole() == Role.CREATOR || user.getRole().implies(Role.CUSTOMER))
                && getterPartner.getByUserId(user.getId()).isPresent();
    }

    private PartnerDTO toDTO(Partner partner) {
        List<User> referrals = userRepository
                .findAllByReferredByIdAndVerifiedAtIsNotNullOrderByCreatedAtDesc(partner.getId());
        return summary(partner.getUser(), partner, referrals, getterReferralReward.getByPartnerId(partner.getId()),
                progress.activations(partner.getId()));
    }

    private PartnerDTO summary(User user, Partner partner, List<User> users,
                               List<ReferralReward> rewards, Map<Long, Instant> activations) {
        Map<Long, List<ReferralReward>> byUser = rewards.stream()
                .collect(Collectors.groupingBy(r -> r.getReferral().getId()));
        List<PartnerReferralDTO> referrals = users.stream().map(u -> {
            List<ReferralReward> earned = byUser.getOrDefault(u.getId(), List.of());
            Instant date = activations.get(u.getId());
            return new PartnerReferralDTO(u.getName(), u.getVerifiedAt().toString(),
                    earned.stream().mapToLong(ReferralReward::reward).sum(), earned.size(),
                    u.getId().toString(), u.invitationRole(), date != null ? date.toString() : null);
        }).toList();
        var creators = group(Role.CREATOR, referrals, false);
        var advertisers = group(Role.CUSTOMER, referrals, partner != null && partner.isLegacyCustomerRate());
        return new PartnerDTO(partner != null, partner == null ? null : partner.getCode(),
                partner != null && partner.getCreatedAt() != null ? partner.getCreatedAt().toString() : null,
                commissionProperties.getPercent(), BigDecimal.valueOf(advertisers.rateBps(), 2),
                referrals.size(), creators.activeCount() + advertisers.activeCount(),
                rewards.stream().mapToLong(ReferralReward::reward).sum(), referrals,
                rewards.stream().map(PartnerRewardDTO::from).toList(), user.getName(),
                partner == null ? accountRole(user) : partner.getOwnerRole(),
                byUser.size(), List.of(creators, advertisers));
    }

    private PartnerDTO.Group group(Role role, List<PartnerReferralDTO> all, boolean legacy) {
        var users = all.stream().filter(r -> r.role() == role).toList();
        int active = (int) users.stream().filter(r -> r.activeAt() != null).count();
        return new PartnerDTO.Group(role, active, users.size(),
                (int) users.stream().filter(r -> r.earnedKopecks() > 0).count(),
                users.stream().mapToLong(PartnerReferralDTO::earnedKopecks).sum(),
                PartnerLevels.rate(role, active, legacy), legacy, PartnerLevels.levels(role));
    }
}
