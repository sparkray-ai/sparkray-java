package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record AssetEntity(String id, String uri, String kind, String name, String description, String note,
                          String coverAssetId, Reference cover, List<Reference> assets, int count, int sortOrder,
                          String voiceAssetId, Reference voiceAsset, String voicePresetId, String voiceProvider,
                          String voiceId, String voiceLabel, String voicePreviewUrl, Instant createdAt, Instant updatedAt) {
    public AssetEntity {
        assets = Internal.emptyIfNull(assets);
    }

    /** Store the URI. The preview URL is short-lived. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Reference(String id, String uri, String kind, String name, String contentType, long bytes,
                            String previewUrl, Instant previewUrlExpiresAt, Integer width, Integer height,
                            Double durationSeconds, String model, String source, String sourceId, boolean favorite,
                            Instant createdAt) {}
}
