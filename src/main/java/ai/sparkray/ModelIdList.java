package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ModelIdList(String object, List<ModelId> data) {
    public ModelIdList {
        data = Internal.emptyIfNull(data);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelId(String id, String object, Long created, @JsonProperty("owned_by") String ownedBy,
                          String modality, List<String> tasks) {}
}
