package ru.trafficmarkering.service.campaign.impl;

import ru.trafficmarkering.dto.campaign.CampaignMaterialDTO;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignMaterial;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.service.storage.FileStorage;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

final class CampaignMaterials {

    private CampaignMaterials() {
    }

    static Set<UUID> folderIds(List<CampaignMaterial> materials) {
        return materials.stream().map(CampaignMaterial::getCharacterId).filter(Objects::nonNull).collect(Collectors.toSet());
    }

    static List<CampaignMaterialDTO> toDTO(Campaign campaign, FileStorage fileStorage,
                                           GetterCampaign campaigns, boolean includeHidden) {
        var ids = folderIds(campaign.getMaterials());
        Map<UUID, String> folders = ids.isEmpty() ? Map.of()
                : campaigns.materialFolders(campaign.getId(), ids, includeHidden);
        return campaign.getMaterials().stream()
                .map(material -> CampaignMaterialDTO.from(material, fileUrl(material, fileStorage),
                        material.getCharacterId() == null ? null : folders.get(material.getCharacterId())))
                .toList();
    }

    private static String fileUrl(CampaignMaterial material, FileStorage fileStorage) {
        if (!material.isFile()) {
            return null;
        }
        return fileStorage.presignedUrl(material.getFileKey(), material.getTitle(), material.opensInBrowser());
    }
}
