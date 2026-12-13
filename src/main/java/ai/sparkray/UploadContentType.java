package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Common media types for direct upload, with the file extensions they are inferred from.
 *
 * <p>A convenience, not a list the API restricts uploads to: the upload ticket takes any media type
 * as a plain string ({@link SparkRayClient#createUploadUrl(String, long)}), and whether a model
 * accepts the file is decided when the task input is validated. A publicly reachable HTTPS URL can
 * be placed in model input directly and needs no upload at all.
 *
 * <p>{@link #APPLICATION_OCTET_STREAM} carries LoRA weights: a {@code .safetensors} file, for a
 * model input's {@code loras[].path}.
 */
public enum UploadContentType {

    /** JPEG image. */
    IMAGE_JPEG("image/jpeg"),
    /** PNG image. */
    IMAGE_PNG("image/png"),
    /** WebP image. */
    IMAGE_WEBP("image/webp"),
    /** GIF image. */
    IMAGE_GIF("image/gif"),
    /** MP4 video. */
    VIDEO_MP4("video/mp4"),
    /** WebM video. */
    VIDEO_WEBM("video/webm"),
    /** MP3 audio. */
    AUDIO_MPEG("audio/mpeg"),
    /** WAV audio. */
    AUDIO_WAV("audio/wav"),
    /** PDF document. */
    APPLICATION_PDF("application/pdf"),
    /** Legacy Word document ({@code .doc}). */
    APPLICATION_MSWORD("application/msword"),
    /** Word document ({@code .docx}). */
    APPLICATION_DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    /** Legacy Excel workbook ({@code .xls}). */
    APPLICATION_MS_EXCEL("application/vnd.ms-excel"),
    /** Excel workbook ({@code .xlsx}). */
    APPLICATION_XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    /** Legacy PowerPoint deck ({@code .ppt}). */
    APPLICATION_MS_POWERPOINT("application/vnd.ms-powerpoint"),
    /** PowerPoint deck ({@code .pptx}). */
    APPLICATION_PPTX("application/vnd.openxmlformats-officedocument.presentationml.presentation"),
    /** Keynote deck ({@code .key}). */
    APPLICATION_KEYNOTE("application/vnd.apple.keynote"),
    /** Pages document ({@code .pages}). */
    APPLICATION_PAGES("application/vnd.apple.pages"),
    /** Numbers spreadsheet ({@code .numbers}). */
    APPLICATION_NUMBERS("application/vnd.apple.numbers"),
    /** Plain UTF-8 text ({@code .txt}). */
    TEXT_PLAIN("text/plain"),
    /** Markdown ({@code .md}). */
    TEXT_MARKDOWN("text/markdown"),
    /**
     * LoRA weights ({@code .safetensors}), whose URI goes in {@code loras[].path}. Weights that are
     * already hosted at a public HTTPS URL can be imported with
     * {@link SparkRayClient#importFile(String)} instead of uploaded.
     */
    APPLICATION_OCTET_STREAM("application/octet-stream");

    private static final Map<String, UploadContentType> BY_EXTENSION = Map.ofEntries(
            Map.entry("jpg", IMAGE_JPEG),
            Map.entry("jpeg", IMAGE_JPEG),
            Map.entry("png", IMAGE_PNG),
            Map.entry("webp", IMAGE_WEBP),
            Map.entry("gif", IMAGE_GIF),
            Map.entry("mp4", VIDEO_MP4),
            Map.entry("webm", VIDEO_WEBM),
            Map.entry("mp3", AUDIO_MPEG),
            Map.entry("wav", AUDIO_WAV),
            Map.entry("pdf", APPLICATION_PDF),
            Map.entry("doc", APPLICATION_MSWORD),
            Map.entry("docx", APPLICATION_DOCX),
            Map.entry("xls", APPLICATION_MS_EXCEL),
            Map.entry("xlsx", APPLICATION_XLSX),
            Map.entry("ppt", APPLICATION_MS_POWERPOINT),
            Map.entry("pptx", APPLICATION_PPTX),
            Map.entry("key", APPLICATION_KEYNOTE),
            Map.entry("pages", APPLICATION_PAGES),
            Map.entry("numbers", APPLICATION_NUMBERS),
            Map.entry("txt", TEXT_PLAIN),
            Map.entry("md", TEXT_MARKDOWN),
            Map.entry("markdown", TEXT_MARKDOWN),
            Map.entry("safetensors", APPLICATION_OCTET_STREAM));

    private final String mediaType;

    UploadContentType(String mediaType) {
        this.mediaType = mediaType;
    }

    /**
     * The IANA media type sent to the service.
     *
     * @return the media type string, for example {@code image/png}
     */
    @JsonValue
    public String mediaType() {
        return mediaType;
    }

    /**
     * Whether this is one of the reference document types rather than an image, audio, video or
     * LoRA weights.
     *
     * @return true for PDF, Office, iWork, plain text and Markdown
     */
    public boolean document() {
        return !mediaType.startsWith("image/") && !mediaType.startsWith("audio/")
                && !mediaType.startsWith("video/") && this != APPLICATION_OCTET_STREAM;
    }

    /**
     * The largest size an upload ticket may declare, the same for every type:
     * {@link SparkRayClient#MAX_UPLOAD_BYTES}.
     *
     * <p>Checked locally so an oversized file fails before it is uploaded; the ticket returned by
     * the service carries the authoritative limit in {@link UploadTicket#maxBytes()}.
     *
     * @return the ceiling, in bytes
     */
    public long maxBytes() {
        return SparkRayClient.MAX_UPLOAD_BYTES;
    }

    /**
     * Resolves a media type string.
     *
     * @param mediaType for example {@code image/png}; parameters such as {@code ; charset} are
     *                  not accepted because the service matches the type exactly
     * @return the matching constant
     * @throws IllegalArgumentException when the type is not one of these constants; such a type can
     *                                  still be uploaded with
     *                                  {@link SparkRayClient#createUploadUrl(String, long)}
     */
    public static UploadContentType fromMediaType(String mediaType) {
        String normalized = Internal.requireText(mediaType, "mediaType").toLowerCase(Locale.ROOT);
        for (UploadContentType type : values()) {
            if (type.mediaType.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("unsupported upload media type: " + mediaType);
    }

    // The extension table, for the test that every constant can be inferred from some file name.
    static Map<String, UploadContentType> byExtension() {
        return BY_EXTENSION;
    }

    /**
     * Guesses the media type from a file name extension.
     *
     * @param fileName a file name or path
     * @return the matching constant, or empty when the extension is unknown or absent
     */
    public static Optional<UploadContentType> fromFileName(String fileName) {
        if (fileName == null) {
            return Optional.empty();
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_EXTENSION.get(fileName.substring(dot + 1).toLowerCase(Locale.ROOT)));
    }
}
