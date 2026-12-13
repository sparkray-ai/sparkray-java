package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * A file saved in the asset library.
 *
 * <p><b>Store {@link #uri()}, never {@link #previewUrl()}.</b> The {@code uri} is the stable
 * reference that goes into any media field of a model input, and it keeps working until the asset
 * is deleted. The signed URL is short-lived; nothing in the API returns a public or permanent link.
 *
 * @param id                  the asset identifier, {@code ast_...}
 * @param uri                 the stable reference, {@code sparkray://a/ast_...}; it is never a
 *                            downloadable link
 * @param name                up to 120 characters
 * @param kind                image, video or audio
 * @param contentType         the media type the service measured
 * @param bytes               the stored size
 * @param width               pixel width, for images and video
 * @param height              pixel height, for images and video
 * @param durationSeconds     measured duration, for audio and video
 * @param source              where the file came from
 * @param sourceId            the task or upload it was saved from
 * @param createdAt           when the asset was saved
 * @param previewUrl          the short-lived signed URL, sent as {@code url}; empty when signing
 *                            failed. Show it, do not store or share it
 * @param previewUrlExpiresAt when the signed URL stops working, sent as {@code urlExpiresAt}
 * @param favorite            the library's favorite mark
 * @param tags                the asset's tags; empty when it has none
 * @param model               the model that generated the asset; empty for uploads
 * @param existing            true on a save that found the same source already saved
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Asset(String id, String uri, String name, AssetKind kind, String contentType, long bytes,
                    Integer width, Integer height, Double durationSeconds, AssetSource source, String sourceId,
                    Instant createdAt, @JsonProperty("url") String previewUrl,
                    @JsonProperty("urlExpiresAt") Instant previewUrlExpiresAt, boolean favorite, List<String> tags,
                    String model, boolean existing) {

    // An absent tag list becomes an empty one, so callers never null-check it.
    public Asset {
        tags = Internal.emptyIfNull(tags);
    }

    /**
     * The short-lived signed URL, when the service could sign one.
     *
     * @return the signed URL, or empty when signing failed
     */
    public Optional<String> preview() {
        return previewUrl == null || previewUrl.isEmpty() ? Optional.empty() : Optional.of(previewUrl);
    }

    /**
     * The model that generated this asset, when one did.
     *
     * @return the model's public name, or empty for uploads
     */
    public Optional<String> generatedBy() {
        return model == null || model.isEmpty() ? Optional.empty() : Optional.of(model);
    }
}
