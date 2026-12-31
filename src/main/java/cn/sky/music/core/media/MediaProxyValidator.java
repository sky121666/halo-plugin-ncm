package cn.sky.music.core.media;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 同源受控媒体代理校验器：
 * <ul>
 *   <li>封面：仅允许被动栅格图白名单（{@code jpeg/png/webp/gif/avif}），<b>显式禁止 {@code image/svg+xml} / HTML / XML</b>，
 *       并执行<b>魔数字节（magic-byte）嗅探</b>；硬上限 5 MiB；</li>
 *   <li>音频 {@code Range}（RFC 9110 §14.4）：仅接受单字节区间，拒绝多区间（{@code bytes=0-10,20-30}）与 {@code bytes=-0}（返 416）；
 *       校验上游 {@code Content-Range: bytes s-e/total} 合法性，绝不伪造 {@code 206}。</li>
 * </ul>
 */
public final class MediaProxyValidator {

    public static final long MAX_COVER_BYTES = 5L * 1024 * 1024; // 5 MiB
    public static final String COVER_CSP = "sandbox; default-src 'none'";

    public static final Set<String> ALLOWED_IMAGE_TYPES = Set.of(
        "image/jpeg", "image/png", "image/webp", "image/gif", "image/avif"
    );

    private static final Pattern SINGLE_RANGE = Pattern.compile("^bytes=(?:(\\d+)-(\\d*)|-(\\d+))$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTENT_RANGE = Pattern.compile("^bytes (\\d+)-(\\d+)/(\\*|\\d+)$", Pattern.CASE_INSENSITIVE);

    private MediaProxyValidator() {
    }

    /** 校验客户端 {@code Range} 请求头；{@code null}/空白视为无 Range；非法/多区间/bytes=-0 抛 416。 */
    public static String validateClientRangeHeader(String rawHeader) {
        if (rawHeader == null || rawHeader.isBlank()) {
            return null;
        }
        String trimmed = rawHeader.trim();
        if (trimmed.contains(",")) {
            throw new MusicException(MusicErrorCode.RANGE_NOT_SATISFIABLE, "Multi-range requests are rejected");
        }
        Matcher m = SINGLE_RANGE.matcher(trimmed);
        if (!m.matches()) {
            throw new MusicException(MusicErrorCode.RANGE_NOT_SATISFIABLE, "Malformed Range header");
        }
        String suffix = m.group(3);
        if (suffix != null) {
            long n = parseNonNegativeLong(suffix);
            if (n <= 0) {
                throw new MusicException(MusicErrorCode.RANGE_NOT_SATISFIABLE, "Suffix range bytes=-0 is unsatisfiable");
            }
            return "bytes=-" + n;
        }
        long start = parseNonNegativeLong(m.group(1));
        String endStr = m.group(2);
        if (endStr != null && !endStr.isEmpty()) {
            long end = parseNonNegativeLong(endStr);
            if (end < start) {
                throw new MusicException(MusicErrorCode.RANGE_NOT_SATISFIABLE, "Range end < start");
            }
            return "bytes=" + start + "-" + end;
        }
        return "bytes=" + start + "-";
    }

    /** 校验上游 206 响应的 {@code Content-Range} 头是否符合 RFC 9110 §14.4。 */
    public static void assertValidContentRange(String contentRange) {
        if (contentRange == null || contentRange.isBlank()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Upstream 206 missing Content-Range");
        }
        Matcher m = CONTENT_RANGE.matcher(contentRange.trim());
        if (!m.matches()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Malformed upstream Content-Range: " + contentRange);
        }
        long start = parseNonNegativeLong(m.group(1), MusicErrorCode.PROTOCOL_ERROR, "Upstream Content-Range number overflow");
        long end = parseNonNegativeLong(m.group(2), MusicErrorCode.PROTOCOL_ERROR, "Upstream Content-Range number overflow");
        if (end < start) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid upstream Content-Range end < start");
        }
        String totalStr = m.group(3);
        if (!"*".equals(totalStr)) {
            long total = parseNonNegativeLong(totalStr, MusicErrorCode.PROTOCOL_ERROR, "Upstream Content-Range number overflow");
            if (end >= total) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid upstream Content-Range end >= total");
            }
        }
    }

    /** 校验封面响应声明的 MIME 与魔数字节严格一致，拒绝 SVG/HTML/XML 及伪装文件（415）。 */
    public static String verifyRasterImage(String declaredContentType, byte[] headBytes) {
        if (declaredContentType == null || declaredContentType.isBlank()) {
            throw new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Missing image Content-Type");
        }
        String mime = declaredContentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        // 旧代理封面 URL 的上游（网易云 CDN 等）会把 JPEG 标成非标准的 image/jpg：只按 image/jpeg 别名放行，
        // 魔数字节仍须是 JPEG，响应与缓存一律输出标准的 image/jpeg。
        if ("image/jpg".equals(mime)) {
            mime = "image/jpeg";
        }
        if (!ALLOWED_IMAGE_TYPES.contains(mime)) {
            throw new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Disallowed image Content-Type: " + mime);
        }
        String sniffed = sniffRasterMime(headBytes);
        if (!mime.equals(sniffed)) {
            throw new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT,
                "Image magic bytes (" + sniffed + ") do not match declared Content-Type (" + mime + ")");
        }
        return mime;
    }

    /** 基于文件头魔数字节识别被动栅格图 MIME，其余（含 SVG/HTML/XML）返回 {@code null}。 */
    public static String sniffRasterMime(byte[] b) {
        if (b == null || b.length < 4) return null;
        // JPEG: FF D8 FF
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (b.length >= 8
            && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
            && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
            return "image/png";
        }
        // GIF: GIF87a / GIF89a
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
            && (b[4] == '7' || b[4] == '9') && b[5] == 'a') {
            return "image/gif";
        }
        // WebP: RIFF....WEBP
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
            && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image/webp";
        }
        // AVIF: ....ftypavif / ftypavis
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p'
            && b[8] == 'a' && b[9] == 'v' && b[10] == 'i' && (b[11] == 'f' || b[11] == 's')) {
            return "image/avif";
        }
        return null;
    }

    /** 校验上游音频媒体类型（拒绝 text/html、image/svg+xml、application/javascript 等可执行响应）。 */
    public static String validateAudioContentType(String declaredContentType) {
        if (declaredContentType == null || declaredContentType.isBlank()) {
            return "application/octet-stream";
        }
        String mime = declaredContentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (mime.startsWith("audio/") || mime.equals("application/octet-stream")
            || mime.equals("video/mp4") || mime.equals("application/ogg")) {
            return mime;
        }
        throw new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Disallowed audio Content-Type: " + mime);
    }

    private static long parseNonNegativeLong(String digits) {
        return parseNonNegativeLong(digits, MusicErrorCode.RANGE_NOT_SATISFIABLE, "Range number overflow");
    }

    private static long parseNonNegativeLong(String digits, MusicErrorCode overflowCode, String overflowMessage) {
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            throw new MusicException(overflowCode, overflowMessage, e);
        }
    }
}
