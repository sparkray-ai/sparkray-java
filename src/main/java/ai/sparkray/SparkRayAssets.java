package ai.sparkray;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The asset library the key reaches: the personal library for a personal key, the team's shared
 * library for a team key.
 *
 * <p>Reach it as {@link SparkRayClient#assets()}; it is not constructed directly. Saved files are kept
 * until they are deleted, each with a stable {@code sparkray://a/<id>} {@link Asset#uri()} that works in
 * any media field of model inputs sent with keys of the same workspace. An upload's
 * {@code sparkray://f/} URI lasts one day; a saved asset does not expire.
 *
 * <p>With a team key, what may change follows the current role of the member who created the key:
 * owner and admin can save, rename, favorite and delete anything; developer can save, and rename,
 * favorite or delete what they saved; billing and readonly can only read and use assets.
 *
 * <p>Responses never contain a public or permanent link. {@link Asset#previewUrl()} is a
 * short-lived signed URL, so store {@link Asset#uri()}, never the signed URL.
 *
 * <p>Every method accepts an asset either as its bare id ({@code ast_...}) or as its
 * {@code sparkray://a/ast_...} reference, and refuses a blank one locally, before any request. A
 * refusal from the service is a {@link SparkRayApiException}. Reading needs the {@code read_assets}
 * permission and changing needs {@code manage_assets}; a key without it gets HTTP 403.
 *
 * <p>No call here is billed per request.
 *
 * <p>Instances are immutable and safe to share, like the client that owns them.
 */
public final class SparkRayAssets {

    // The longest name the API contract accepts, in characters. Used only to cut the default name
    // taken from a file name, never to refuse a name the caller chose: that check is the service's.
    private static final int DEFAULT_NAME_MAX_CODE_POINTS = 120;

    private final SparkRayClient client;

    SparkRayAssets(SparkRayClient client) {
        this.client = client;
    }

    /**
     * Saves a file to the library under a freshly generated {@code Idempotency-Key}.
     *
     * <p>The service requires the key on every save. Generating one per call also makes this
     * call's own transport retries safe: they all carry the same key, so a save whose response was
     * lost is answered from the first attempt instead of being stored twice. Saving the same source
     * again returns the asset you already have and uses no extra space.
     *
     * @param request what to save, and from where
     * @return the saved, or already saved, asset
     * @throws NullPointerException    when {@code request} is null
     * @throws SparkRayApiException    when the service refuses the save; {@link SparkRayApiException#reason()}
     *                                 carries the service's machine reason when it sent one
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public Asset create(CreateAssetRequest request) {
        return create(request, null);
    }

    /**
     * Saves a file to the library under a caller-chosen {@code Idempotency-Key}.
     *
     * <p>Pass your own key to replay one save safely after an uncertain response, for example
     * across a process restart. The service binds the key to the exact request; a changed request
     * needs a new key.
     *
     * @param request        what to save, and from where
     * @param idempotencyKey at most 255 characters; {@code null} generates a fresh one, while a
     *                       blank key is refused rather than silently replaced
     * @return the saved, or already saved, asset
     * @throws NullPointerException     when {@code request} is null
     * @throws IllegalArgumentException when the key is blank, contains a line break or exceeds 255
     *                                  characters
     * @throws SparkRayException        when the service refuses the save; see
     *                                  {@link #create(CreateAssetRequest)}
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public Asset create(CreateAssetRequest request, String idempotencyKey) {
        Objects.requireNonNull(request, "request");
        String key = idempotencyKey == null
                ? UUID.randomUUID().toString()
                : SparkRayClient.requireIdempotencyKey(idempotencyKey);
        return client.call("POST", "/assets", request, Map.of("Idempotency-Key", key), true,
                client.requestTimeout(), Asset.class);
    }

    /**
     * Lists every asset in the library, newest first.
     *
     * @return every asset, in one response
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public AssetPage list() {
        return list(AssetFilter.all());
    }

    /**
     * Lists every asset matching a filter ({@code GET /api/v1/assets}).
     *
     * <p>The listing is not paginated: one request returns every match, and
     * {@link AssetPage#nextCursor()} is null.
     *
     * @param filter the filter and order to apply; use {@link AssetFilter#all()} for none
     * @return every matching asset, in one response
     * @throws NullPointerException    when {@code filter} is null
     * @throws SparkRayException       when the service rejects the request: 400 for a filter it does
     *                                 not support, 403 for a key without the {@code read_assets}
     *                                 permission
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public AssetPage list(AssetFilter filter) {
        Objects.requireNonNull(filter, "filter");
        return client.call("GET", "/assets" + filter.toQuery(), null, Map.of(), true, client.requestTimeout(),
                AssetPage.class);
    }

    /**
     * Every asset in the library; a convenience for {@code list().items()}.
     *
     * @return every asset
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public Iterable<Asset> listAll() {
        return listAll(AssetFilter.all());
    }

    /**
     * Every asset matching a filter; a convenience for {@code list(filter).items()}.
     *
     * <p>Makes exactly one request, at call time: the listing is not paginated, so there is no
     * cursor to follow.
     *
     * @param filter the filter and order to apply
     * @return every matching asset
     * @throws NullPointerException    when {@code filter} is null
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public Iterable<Asset> listAll(AssetFilter filter) {
        return list(filter).items();
    }

    /**
     * Fetches one asset with a fresh private preview.
     *
     * @param assetId {@code ast_...} or {@code sparkray://a/ast_...}
     * @return the asset
     * @throws IllegalArgumentException when {@code assetId} is blank or an empty reference
     * @throws SparkRayException        with status 404 when the asset is unknown, belongs to
     *                                  another account or sits in a library this key does not
     *                                  reach; the cases are deliberately indistinguishable
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public Asset get(String assetId) {
        return client.call("GET", assetPath(assetId), null, Map.of(), true, client.requestTimeout(), Asset.class);
    }

    /**
     * Renames an asset, marks or unmarks it as a favorite, or both.
     *
     * <p>Only the fields given are sent, so a favorite toggle leaves the name alone. The
     * {@code uri} stays the same and nothing is copied. Favorites belong to the library, so
     * everyone in a team sees the same ones. Repeating the request is safe, so it carries no
     * {@code Idempotency-Key} and is retried automatically.
     *
     * @param assetId  {@code ast_...} or {@code sparkray://a/ast_...}
     * @param name     the new name, 1 to 120 characters; {@code null} leaves the name unchanged
     * @param favorite the new favorite mark; {@code null} leaves it unchanged
     * @return the updated asset
     * @throws IllegalArgumentException when {@code assetId} is blank, or when both {@code name} and
     *                                  {@code favorite} are null: the service would answer that with
     *                                  a misleading "invalid name", so it is refused before sending
     * @throws SparkRayException        with status 404 for an asset this key cannot see, or 403 when
     *                                  the key lacks the {@code manage_assets} permission
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public Asset update(String assetId, String name, Boolean favorite) {
        String path = assetPath(assetId);
        if (name == null && favorite == null) {
            throw new IllegalArgumentException("update needs a name, a favorite flag, or both");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (name != null) {
            body.put("name", name);
        }
        if (favorite != null) {
            body.put("favorite", favorite);
        }
        return client.call("PATCH", path, body, Map.of(), true, client.requestTimeout(), Asset.class);
    }

    /**
     * Deletes an asset.
     *
     * <p>Its {@code uri} stops working in new requests. A network failure or 5xx is retried
     * automatically; when an earlier attempt did delete the asset before its response was lost,
     * the retry is answered with 404.
     *
     * @param assetId {@code ast_...} or {@code sparkray://a/ast_...}
     * @return the deletion result
     * @throws IllegalArgumentException when {@code assetId} is blank or an empty reference
     * @throws SparkRayException        with status 404 for an unknown or already deleted asset, and
     *                                  403 when the key lacks the {@code manage_assets} permission
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public AssetDeleted delete(String assetId) {
        return client.call("DELETE", assetPath(assetId), null, Map.of(), true, client.requestTimeout(),
                AssetDeleted.class);
    }

    /**
     * Uploads a local file and saves it to the library, named after the file.
     *
     * @param path the file to upload; its media type is inferred from the extension
     * @return the saved asset
     * @throws IOException see {@link #uploadFile(Path, UploadContentType, String)}
     */
    public Asset uploadFile(Path path) throws IOException {
        return uploadFile(path, null, null);
    }

    /**
     * Uploads a local file and saves it to the library under a chosen name.
     *
     * @param path the file to upload; its media type is inferred from the extension
     * @param name the asset name; {@code null} uses the file name
     * @return the saved asset
     * @throws IOException see {@link #uploadFile(Path, UploadContentType, String)}
     */
    public Asset uploadFile(Path path, String name) throws IOException {
        return uploadFile(path, null, name);
    }

    /**
     * Uploads a local file and saves it to the library in one call.
     *
     * <p>The upload is {@link SparkRayClient#uploadFile(Path, UploadContentType)}, so its media types
     * and size limits apply; the save is {@link #create(CreateAssetRequest)} from that upload. Every
     * call uploads again, so there is no idempotency key to pass: the save uses a fresh one for its
     * own retries. When the upload fails nothing is saved.
     *
     * @param path        the file to upload
     * @param contentType its media type; {@code null} infers it from the extension
     * @param name        the asset name; {@code null} uses the file name, cut to 120 characters
     * @return the saved asset
     * @throws NullPointerException     when {@code path} is null
     * @throws IllegalArgumentException when the type cannot be inferred, or the file is empty or
     *                                  above the type's ceiling
     * @throws IOException              when the file cannot be read
     * @throws SparkRayUploadException     when storage refuses the transfer
     * @throws SparkRayException        when the ticket, the commit or the save is refused
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public Asset uploadFile(Path path, UploadContentType contentType, String name) throws IOException {
        Objects.requireNonNull(path, "path");
        UploadedFile uploaded = contentType == null ? client.uploadFile(path) : client.uploadFile(path, contentType);
        String chosen = name != null ? name : defaultName(path);
        return create(CreateAssetRequest.fromUpload(uploaded.fileId()).withName(chosen));
    }

    // Cut on code points rather than chars, so a default name never ends in half a surrogate pair.
    private static String defaultName(Path path) {
        Path fileName = path.getFileName();
        if (fileName == null) {
            return null;
        }
        String name = fileName.toString().trim();
        if (name.isEmpty()) {
            return null;
        }
        StringBuilder cut = new StringBuilder();
        name.codePoints().limit(DEFAULT_NAME_MAX_CODE_POINTS).forEach(cut::appendCodePoint);
        return cut.toString();
    }

    private static String assetPath(String assetId) {
        return "/assets/" + Internal.encodePathSegment(Internal.bareAssetId(assetId, "assetId"));
    }
}
