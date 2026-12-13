package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Objects;

/**
 * What to save into the asset library, and from where. Build one with a factory method rather than
 * the canonical constructor; each factory fills exactly the fields its source needs.
 *
 * <ul>
 *   <li>{@link #fromTaskOutput(String)} or {@link #fromTaskOutput(String, String)}: one output of
 *       one of your own successful tasks. Name the output by its {@link TaskAsset#key()}; the key
 *       may be left out only when the task has a single output.</li>
 *   <li>{@link #fromUpload(String)}: a committed upload, as {@code fil_...} or
 *       {@code sparkray://f/fil_...}.</li>
 * </ul>
 *
 * <p>The service accepts no other source and refuses unknown body fields with HTTP 400, which is
 * why there is no field here beyond the ones the API contract lists. Saving the same source again
 * returns the asset you already have, with {@link Asset#existing()} set.
 *
 * @param source the source kind, never {@link AssetSource#UNKNOWN}
 * @param taskId for {@link AssetSource#TASK_OUTPUT}: the task whose output to save
 * @param key    for {@link AssetSource#TASK_OUTPUT}: the output key; required by the service when
 *               the task has more than one output
 * @param fileId for {@link AssetSource#UPLOAD}: the committed upload
 * @param name   optional display name, up to 120 characters
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CreateAssetRequest(AssetSource source, String taskId, String key, String fileId, String name) {

    public CreateAssetRequest {
        Objects.requireNonNull(source, "source");
        if (source == AssetSource.UNKNOWN) {
            throw new IllegalArgumentException("UNKNOWN is this client's fallback, not a source to save from");
        }
        taskId = taskId == null ? null : Internal.requireIdentifier(taskId, "taskId");
        fileId = fileId == null ? null : Internal.requireIdentifier(fileId, "fileId");
        // Each source needs its own field. Checking only that much is deliberate: what else the
        // service accepts alongside it is the service's rule to enforce.
        switch (source) {
            case TASK_OUTPUT -> Internal.requireText(taskId, "taskId");
            case UPLOAD -> Internal.requireText(fileId, "fileId");
            default -> throw new IllegalArgumentException("unsupported source " + source);
        }
    }

    /**
     * The only output of a successful task.
     *
     * <p>The service refuses this with HTTP 400 when the task has more than one output; use
     * {@link #fromTaskOutput(String, String)} for those.
     *
     * @param taskId the task that produced the output
     * @return the request
     * @throws IllegalArgumentException when {@code taskId} is blank
     */
    public static CreateAssetRequest fromTaskOutput(String taskId) {
        return new CreateAssetRequest(AssetSource.TASK_OUTPUT, taskId, null, null, null);
    }

    /**
     * One output of a successful task, picked by its key.
     *
     * @param taskId the task that produced the output
     * @param key    the output's {@link TaskAsset#key()}
     * @return the request
     * @throws IllegalArgumentException when either argument is blank
     */
    public static CreateAssetRequest fromTaskOutput(String taskId, String key) {
        return new CreateAssetRequest(AssetSource.TASK_OUTPUT, taskId, Internal.requireText(key, "key"), null, null);
    }

    /**
     * A committed upload.
     *
     * @param fileId {@code fil_...} or {@code sparkray://f/fil_...}, for example
     *               {@link UploadedFile#fileId()}
     * @return the request
     * @throws IllegalArgumentException when {@code fileId} is blank
     */
    public static CreateAssetRequest fromUpload(String fileId) {
        return new CreateAssetRequest(AssetSource.UPLOAD, null, null, fileId, null);
    }

    /**
     * Sets the display name.
     *
     * @param value up to 120 characters; {@code null} leaves the service default
     * @return a copy with the name set
     */
    public CreateAssetRequest withName(String value) {
        return new CreateAssetRequest(source, taskId, key, fileId, value);
    }
}
