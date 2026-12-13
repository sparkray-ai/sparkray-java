package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The outcome of deleting an asset.
 *
 * <p>An unknown or already deleted asset is answered with HTTP 404 instead, so a repeated delete
 * surfaces as a {@link SparkRayApiException} with {@link SparkRayErrorKind#NOT_FOUND}.
 *
 * @param id      the asset that was deleted
 * @param deleted always true
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AssetDeleted(String id, boolean deleted) {
}
