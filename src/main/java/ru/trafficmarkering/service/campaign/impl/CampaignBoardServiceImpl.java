package ru.trafficmarkering.service.campaign.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.dto.campaign.CampaignBoardDTO;
import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.profile.CustomerProfile;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.GetterCustomerProfile;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignBoardService;
import ru.trafficmarkering.service.storage.FileStorage;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
class CampaignBoardServiceImpl implements CampaignBoardService {

    private final GetterCampaign getterCampaign;
    private final GetterApplication getterApplication;
    private final GetterCustomerProfile getterCustomerProfile;
    private final FileStorage fileStorage;
    private final CurrentUserService currentUserService;

    @Override
    @Transactional(readOnly = true)
    public List<CampaignBoardDTO> getBoard() {
        List<Campaign> campaigns = getterCampaign.getActive();
        Map<Long, CustomerProfile> profiles = customerProfiles(campaigns);
        boolean guest = !currentUserService.isAuthenticated();
        return campaigns.stream()
                .map(campaign -> CampaignBoardDTO.from(campaign,
                        campaign.getCustomer(),
                        profileOf(campaign.getCustomer(), profiles),
                        fileStorage.presignedUrl(campaign.getPhotoKey()),
                        (int) getterApplication.countByCampaignId(campaign.getId())))
                .map(card -> guest ? card.forGuest() : card)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignDTO getByPublicId(String publicId) {
        // Паузу и завершение не прячем: ссылку могли сохранить, пока объявление было активным,
        // и креатору честнее увидеть карточку со статусом «на паузе», чем 404.
        // Черновик — другое дело: он ещё не опубликован, и бриф с бюджетом видит только заказчик
        // (через /api/campaigns/{id}). Отвечаем так же, как на несуществующий номер, чтобы не подтверждать его
        Campaign campaign = getterCampaign.getByPublicId(publicId)
                .filter(found -> found.getStatus() != CampaignStatus.DRAFT)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Объявление не найдено: " + publicId));
        List<Application> applications = getterApplication.getByCampaignIdOrderByCreatedAt(campaign.getId());
        long totalViews = applications.stream()
                .filter(Application::isAccruable)
                .mapToLong(application -> application.getViews() != null ? application.getViews() : 0L)
                .sum();
        CustomerProfile profile = campaign.getCustomer() != null
                ? getterCustomerProfile.getByUserId(campaign.getCustomer().getId()).orElse(null)
                : null;
        CampaignDTO card = CampaignDTO.from(campaign, campaign.getCustomer(), profile,
                fileStorage.presignedUrl(campaign.getPhotoKey()),
                CampaignMaterials.toDTO(campaign, fileStorage, getterCampaign, false), applications.size(), totalViews)
                .withoutPromoMaterials();
        // Гость видит оффер и оплату, но не заказчика лично, не общий бюджет и не файлы материалов
        return currentUserService.isAuthenticated() ? card : card.forGuest();
    }

    /** Компании заказчиков одним запросом: на доске карточек много, а профиль у каждой свой. */
    private Map<Long, CustomerProfile> customerProfiles(List<Campaign> campaigns) {
        Set<Long> customerIds = campaigns.stream()
                .map(campaign -> userId(campaign.getCustomer()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (customerIds.isEmpty()) {
            return Map.of();
        }
        return getterCustomerProfile.getAllByUserIds(customerIds).stream()
                .collect(Collectors.toMap(profile -> profile.getUser().getId(), Function.identity()));
    }

    private CustomerProfile profileOf(User customer, Map<Long, CustomerProfile> profiles) {
        Long id = userId(customer);
        return id != null ? profiles.get(id) : null;
    }

    private Long userId(User user) {
        return user != null ? user.getId() : null;
    }
}
