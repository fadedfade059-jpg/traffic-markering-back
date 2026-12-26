package ru.trafficmarkering.dto.campaign;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.trafficmarkering.model.campaign.CampaignMaterial;

import java.util.UUID;

@Schema(description = "Материал для креатора: файл со временной ссылкой на скачивание или внешняя ссылка")
public record CampaignMaterialDTO(
        @Schema(description = "FILE или LINK") String kind,
        @Schema(description = "Подпись: имя файла или название ссылки") String title,
        @Schema(description = "Куда вести: для файла — временная ссылка на хранилище, для ссылки — сам адрес") String url,
        @Schema(description = "Ключ файла в хранилище; отправляется обратно при обновлении объявления") String fileKey,
        @Schema(description = "MIME-тип файла; null у ссылки") String contentType,
        @Schema(description = "Размер файла в байтах; null у ссылки") Long sizeBytes,
        @Schema(description = "Файл откроется во вкладке браузера (картинка, PDF, видео), а не скачается") boolean opensInBrowser,
        @Schema(description = "Папка персонажа, null для общих материалов") UUID characterId,
        @Schema(description = "Актуальное название профиля") String characterName
) {
    public CampaignMaterialDTO(String kind, String title, String url, String fileKey, String contentType,
                               Long sizeBytes, boolean opensInBrowser) {
        this(kind, title, url, fileKey, contentType, sizeBytes, opensInBrowser, null, null);
    }

    /** Гостю — только что приложено (название, тип, размер), без ссылки и ключа: открыть можно после входа. */
    public CampaignMaterialDTO withoutAccess() {
        return new CampaignMaterialDTO(kind, title, null, null, contentType, sizeBytes, false);
    }

    public static CampaignMaterialDTO from(CampaignMaterial material, String fileUrl) {
        return from(material, fileUrl, null);
    }

    public static CampaignMaterialDTO from(CampaignMaterial material, String fileUrl, String characterName) {
        boolean file = material.isFile();
        return new CampaignMaterialDTO(
                material.getKind() != null ? material.getKind().name() : null,
                material.getTitle(),
                file ? fileUrl : material.getUrl(),
                file ? material.getFileKey() : null,
                file ? material.getContentType() : null,
                file ? material.getSizeBytes() : null,
                file && material.opensInBrowser(),
                characterName == null ? null : material.getCharacterId(),
                characterName);
    }
}
