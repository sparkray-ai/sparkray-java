package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * The result of an asset listing: every matching asset, in one response.
 *
 * <p>The listing is not paginated. The service sends {@code nextCursor} as {@code null}, so
 * {@link #hasMore()} is false; both are kept so that code written against an earlier release still
 * compiles.
 *
 * @param items      every matching asset
 * @param nextCursor always {@code null}; the listing is not paginated
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AssetPage(List<Asset> items, String nextCursor) {

    public AssetPage {
        items = Internal.emptyIfNull(items);
    }

    /**
     * Whether another page follows. The listing is not paginated, so this is false for every
     * response the service documents.
     *
     * @return true only when the service sent a non-empty {@code nextCursor}
     */
    public boolean hasMore() {
        return nextCursor != null && !nextCursor.isEmpty();
    }
}
