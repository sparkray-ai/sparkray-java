package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record AssetsUsage(Tier tier, long bytes, int count, long limitBytes, long maxBytes, int maxCount,
                          boolean full, Totals usage, Limits limits, List<Tier> tiers, Tier nextTier,
                          BigDecimal lifetimeTopupUsd, BigDecimal topupToNextTierUsd) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Tier(String id, String name, BigDecimal minTopupUsd, long maxBytes, int maxCount,
                       long maxFileBytes) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Totals(long bytes, int count) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Limits(String tier, int maxCount, long maxBytes, long maxFileBytes, long globalMaxBytes,
                         int nameMaxChars) {}
}
