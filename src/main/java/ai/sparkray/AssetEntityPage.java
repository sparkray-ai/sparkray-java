package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record AssetEntityPage(List<AssetEntity> items, String nextCursor) {
    public AssetEntityPage {
        items = Internal.emptyIfNull(items);
    }
}
