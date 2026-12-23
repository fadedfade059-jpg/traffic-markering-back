package ru.trafficmarkering.service.campaign;

import ru.trafficmarkering.dto.application.ApplicationDTO;
import ru.trafficmarkering.dto.campaign.CampaignCreateUpdateRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignDTO;
import ru.trafficmarkering.dto.campaign.CampaignHandoffRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignStatusUpdateRequestDTO;
import ru.trafficmarkering.dto.campaign.CampaignTransferRequestDTO;
import ru.trafficmarkering.model.campaign.Campaign;

import java.util.List;
import java.util.UUID;

/**
 * Кабинет заказчика: свои объявления и отклики по ним.
 * Текущего пользователя сервис достаёт сам — контроллер про авторизацию не знает.
 */
public interface CampaignService {

    /** Объявления текущего заказчика, новые сверху. */
    List<CampaignDTO> getMyCampaigns();

    CampaignDTO startDraft(boolean restart);

    CampaignDTO create(CampaignCreateUpdateRequestDTO request);

    CampaignDTO getById(UUID id);

    CampaignDTO update(UUID id, CampaignCreateUpdateRequestDTO request);

    CampaignDTO updateStatus(UUID id, CampaignStatusUpdateRequestDTO request);

    /** Удаляет объявление; если по нему уже есть отклики — 409. */
    void delete(UUID id);

    /** Старый режим без откликов: освободить прежний бюджет и при необходимости выделить новый. */
    CampaignDTO transfer(UUID id, CampaignTransferRequestDTO request);

    /** Передать существующее объявление с историей и резервом без операций по кошелькам. */
    CampaignDTO handoff(UUID id, CampaignHandoffRequestDTO request);

    /** Отклики по объявлению — для карточки объявления в кабинете заказчика. */
    List<ApplicationDTO> getApplications(UUID campaignId);

    /**
     * Объявление, которым владеет заказчик: 404 — нет такого, 403 — чужое.
     * Нужна и сервису откликов: заказчик может трогать отклики только на своих объявлениях.
     */
    Campaign requireOwned(UUID campaignId, Long customerId);
}
