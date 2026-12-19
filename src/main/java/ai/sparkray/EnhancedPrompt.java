package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;

@JsonIgnoreProperties(ignoreUnknown = true)
public record EnhancedPrompt(String prompt, BigDecimal costUsd, String taskId, boolean settled, boolean replayed) {}
