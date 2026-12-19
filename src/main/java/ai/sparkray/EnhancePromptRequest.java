package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Options for a paid rewrite. Null options are omitted. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EnhancePromptRequest(String prompt, @JsonProperty("task") String taskType, String approach,
                                   String look, String model, String locale, String language, String direction) {
    public EnhancePromptRequest {
        prompt = Internal.requireText(prompt, "prompt");
    }

    public EnhancePromptRequest(String prompt, String taskType, String approach, String look) {
        this(prompt, taskType, approach, look, null, null, null, null);
    }
}
