package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;

/**
 * A task submission.
 *
 * <p>{@code input} is a map rather than a typed object because it genuinely is model-specific:
 * the service validates it against the selected model's {@link ApiModel#inputSchema()}, and no
 * field set is shared across models. Values may be any type Jackson can serialize.
 *
 * <p>Media fields accept a public HTTPS URL, a committed {@code sparkray://f/fil_...} URI from
 * {@link SparkRayClient#uploadBytes}, or a saved {@code sparkray://a/ast_...} asset.
 *
 * @param model        an identifier from the catalogue
 * @param input        payload for that model's schema
 * @param callBackUrl  optional public HTTPS endpoint that receives {@code task.succeeded} /
 *                     {@code task.failed}; sent as {@code webhookUrl}. Verify what arrives there
 *                     with {@link CallbackSignatureVerifier}
 * @param expectedCost optional positive USD amount, normally a quote's {@code amountUsd}. When the
 *                     service would reserve more, it refuses with 409 and creates nothing
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CreateTaskRequest(String model, Map<String, Object> input,
                                @JsonProperty("webhookUrl") String callBackUrl,
                                @JsonSerialize(using = UsdAmountSerializer.class) BigDecimal expectedCost) {

    // input is defensively copied here: mutating that map after submission must not change what
    // has already gone out.
    public CreateTaskRequest {
        model = Internal.requireText(model, "model");
        input = Internal.unmodifiableCopy(Objects.requireNonNull(input, "input"));
        if (expectedCost != null && expectedCost.signum() <= 0) {
            throw new IllegalArgumentException("expectedCost must be a positive USD amount");
        }
    }

    /**
     * A submission with no webhook and no expected cost.
     *
     * @param model an identifier from the catalogue
     * @param input payload for that model's schema
     * @return the request
     * @throws IllegalArgumentException when {@code model} is blank
     * @throws NullPointerException     when {@code input} is null
     */
    public static CreateTaskRequest of(String model, Map<String, Object> input) {
        return new CreateTaskRequest(model, input, null, null);
    }

    /**
     * Adds a webhook for the task's terminal event.
     *
     * @param url a public HTTPS endpoint; anything else is refused by the service
     * @return a new request
     */
    public CreateTaskRequest withCallBackUrl(String url) {
        return new CreateTaskRequest(model, input, url, expectedCost);
    }

    /**
     * Sets the amount the caller agreed to, so that a higher reservation is refused rather than
     * made.
     *
     * @param amount a positive USD amount, normally {@link QuoteCheck#expectedCost()}; {@code null}
     *               removes it
     * @return a new request
     * @throws IllegalArgumentException when {@code amount} is zero or negative
     */
    public CreateTaskRequest withExpectedCost(BigDecimal amount) {
        return new CreateTaskRequest(model, input, callBackUrl, amount);
    }

    /**
     * Sets {@code expectedCost} to the amount of a quote that passed the spend guard, exactly as
     * it was quoted.
     *
     * @param check the result of {@link SpendGuard#check(TaskQuote, BigDecimal)}
     * @return a new request
     * @throws NullPointerException when {@code check} is null
     */
    public CreateTaskRequest withExpectedCost(QuoteCheck check) {
        Objects.requireNonNull(check, "check");
        return withExpectedCost(new BigDecimal(check.expectedCost()));
    }
}
