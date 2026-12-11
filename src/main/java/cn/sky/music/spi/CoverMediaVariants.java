package cn.sky.music.spi;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** URL and dimension rules for the three fixed Folia Web cover sources. */
public final class CoverMediaVariants {

    public static final String QQ_ALBUM_TEMPLATE = "https://y.gtimg.cn/music/photo_new/T002R500x500M000%s.jpg";
    private static final int MAX_REQUEST_SIZE = 1200;
    private static final int MAX_URL_BYTES = 360;
    private static final Pattern QQ_ALBUM_ID = Pattern.compile("[A-Za-z0-9]{1,32}");
    private static final Pattern QQ_PHOTO = Pattern.compile("(T00[12])(?:R(\\d+)x\\d+)?(M000)");
    private static final Pattern QQ_PLAYLIST = Pattern.compile("^(/music_cover/[^/]+/)(\\d+)$");
    private static final Pattern KUGOU_PATH = Pattern.compile("(/(?:stdmusic|soft/collection)/)(\\d+)(/)");
    private static final Pattern NETEASE_SHARD = Pattern.compile("p\\d+\\.music\\.126\\.net");
    private static final Pattern SIZE = Pattern.compile("[1-9][0-9]{0,3}");

    private CoverMediaVariants() {
    }

    public enum Family {
        QQ_PHOTO("qq-photo"), QQ_PLAYLIST("qq-playlist"), KUGOU("kugou"),
        NETEASE("netease"), FIXED("fixed");

        private final String wireName;

        Family(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public static boolean supports(String provider) {
        return "qq".equals(provider) || "kugou".equals(provider) || "netease".equals(provider);
    }

    public static ResourceRef refForUrl(String provider, String url) {
        String allowed = directUrl(provider, url);
        if (allowed == null) return null;
        byte[] bytes = allowed.getBytes(StandardCharsets.UTF_8);
        return new ResourceRef(provider, null, ResourceKind.COVER,
            "u:" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    }

    /**
     * 已在授权目录/账号响应里出现、且属于该音源图片 CDN 的封面地址：规整为 HTTPS 后可直接交给浏览器。
     * 只收已知 CDN 主机、无凭据、默认端口的图片地址；其余（含私有地址）返回 {@code null}，仍走服务端代理。
     */
    public static String directUrl(String provider, String url) {
        URI allowed = allowedUri(provider, url);
        if (allowed == null) return null;
        String normalized = allowed.toASCIIString();
        if (normalized.getBytes(StandardCharsets.UTF_8).length > MAX_URL_BYTES) return null;
        return normalized;
    }

    public static Artwork read(String provider, ResourceRef ref) {
        if (ref == null || ref.kind() != ResourceKind.COVER || ref.serverId() != null
            || !provider.equals(ref.provider())) {
            throw invalidRef();
        }
        String item = ref.itemId();
        String url;
        if ("qq".equals(provider) && item.startsWith("a:") && QQ_ALBUM_ID.matcher(item.substring(2)).matches()) {
            url = QQ_ALBUM_TEMPLATE.formatted(item.substring(2));
        } else if (item.startsWith("u:")) {
            try {
                byte[] bytes = Base64.getUrlDecoder().decode(item.substring(2));
                if (bytes.length > MAX_URL_BYTES) throw invalidRef();
                url = new String(bytes, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                throw invalidRef();
            }
        } else {
            throw invalidRef();
        }
        URI allowed = allowedUri(provider, url);
        if (allowed == null) throw invalidRef();
        return new Artwork(allowed, family(provider, allowed));
    }

    private static MusicException invalidRef() {
        return new MusicException(MusicErrorCode.INVALID_REF, "Invalid cover resource");
    }

    private static URI allowedUri(String provider, String raw) {
        if (raw == null || raw.isBlank()) return null;
        String url = raw.trim();
        if (url.startsWith("//")) url = "https:" + url;
        if (url.startsWith("http://")) url = "https://" + url.substring("http://".length());
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getHost() == null
                || (uri.getPort() != -1 && uri.getPort() != 443)) return null;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getRawPath();
            boolean allowed = switch (provider) {
                case "qq" -> host.endsWith(".gtimg.cn") || host.endsWith(".qpic.cn") || host.endsWith(".qlogo.cn")
                    || ("qpic.y.qq.com".equals(host) && QQ_PLAYLIST.matcher(path).matches())
                    || ("y.qq.com".equals(host) && path.startsWith("/music/photo_new/") && QQ_PHOTO.matcher(path).find());
                case "kugou" -> host.endsWith(".kugou.com") || host.endsWith(".kgimg.com") || host.endsWith(".kugou.net");
                case "netease" -> host.endsWith(".music.126.net");
                default -> false;
            };
            return allowed ? uri : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static Family family(String provider, URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
        if ("qq".equals(provider)) {
            if (("y.gtimg.cn".equals(host) || "y.qq.com".equals(host)) && QQ_PHOTO.matcher(path).find()) {
                return Family.QQ_PHOTO;
            }
            if ("qpic.y.qq.com".equals(host) && QQ_PLAYLIST.matcher(path).matches()) return Family.QQ_PLAYLIST;
        }
        if ("kugou".equals(provider) && (host.endsWith(".kugou.com") || host.endsWith(".kgimg.com"))
            && KUGOU_PATH.matcher(path).find()) return Family.KUGOU;
        if ("netease".equals(provider)) return Family.NETEASE;
        return Family.FIXED;
    }

    public record Artwork(URI uri, Family family) {

        public Integer requestedSize() {
            String value = switch (family) {
                case QQ_PHOTO -> capture(QQ_PHOTO, uri.getRawPath(), 2);
                case QQ_PLAYLIST -> capture(QQ_PLAYLIST, uri.getRawPath(), 2);
                case KUGOU -> capture(KUGOU_PATH, uri.getRawPath(), 2);
                case NETEASE -> parameters().stream().filter(Artwork::isNeteaseSize).findFirst()
                    .map(p -> URLDecoder.decode(p.substring(p.indexOf('=') + 1), StandardCharsets.UTF_8)).orElse(null);
                case FIXED -> null;
            };
            if (value == null) return null;
            try {
                int size = Integer.parseInt(value.split("[xXyY]", 2)[0]);
                return size > 0 ? size : null;
            } catch (NumberFormatException ex) {
                return null;
            }
        }

        /** The input of a server-side HMAC. Keep non-dimension parameters in the key. */
        public String identity() {
            String path = uri.getRawPath();
            String query = uri.getRawQuery();
            return switch (family) {
                case QQ_PHOTO -> withQuery(QQ_PHOTO.matcher(path).replaceFirst("$1$3"), query);
                case QQ_PLAYLIST -> withQuery(QQ_PLAYLIST.matcher(path).replaceFirst("$1*"), query);
                case KUGOU -> withQuery(KUGOU_PATH.matcher(path).replaceFirst("$1*$3"), query);
                case NETEASE -> withQuery((NETEASE_SHARD.matcher(uri.getHost().toLowerCase(Locale.ROOT)).matches()
                    ? "" : uri.getHost()) + path, neteaseQuery(null));
                case FIXED -> withQuery(uri.getRawAuthority() + path, query);
            };
        }

        public String target(String variant) {
            String path = uri.getRawPath();
            String query = uri.getRawQuery();
            if (variant == null) return target(path, query);
            if ("original".equals(variant)) {
                return switch (family) {
                    case QQ_PHOTO -> target(QQ_PHOTO.matcher(path).replaceFirst("$1$3"), query);
                    case NETEASE -> target(path, neteaseQuery(null));
                    default -> throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Cover does not have an original variant");
                };
            }
            if (!SIZE.matcher(variant).matches()) throw invalidSize();
            int size = Integer.parseInt(variant);
            if (size > MAX_REQUEST_SIZE) throw invalidSize();
            return switch (family) {
                case QQ_PHOTO -> target(QQ_PHOTO.matcher(path).replaceFirst(m -> qqPhoto(m, size)), query);
                case QQ_PLAYLIST -> target(QQ_PLAYLIST.matcher(path)
                    .replaceFirst(m -> Matcher.quoteReplacement(m.group(1) + (size <= 150 ? 150 : size <= 300 ? 300 : 600))), query);
                case KUGOU -> target(KUGOU_PATH.matcher(path)
                    .replaceFirst(m -> m.group(1) + size + m.group(3)), query);
                case NETEASE -> target(path, neteaseQuery(size));
                case FIXED -> throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Cover cannot be resized");
            };
        }

        private static String qqPhoto(MatchResult match, int size) {
            int bucket = size <= 300 ? 300 : size <= 800 ? 800 : 1200;
            return match.group(1) + "R" + bucket + "x" + bucket + match.group(3);
        }

        private static String capture(Pattern pattern, String value, int group) {
            var matcher = pattern.matcher(value);
            return matcher.find() ? matcher.group(group) : null;
        }

        private List<String> parameters() {
            String raw = uri.getRawQuery();
            return raw == null || raw.isEmpty() ? List.of() : Arrays.asList(raw.split("&", -1));
        }

        private String neteaseQuery(Integer size) {
            List<String> parts = new ArrayList<>(parameters());
            parts.removeIf(Artwork::isNeteaseSize);
            if (size != null) parts.add("param=" + size + "y" + size);
            return parts.isEmpty() ? null : String.join("&", parts);
        }

        private static boolean isNeteaseSize(String parameter) {
            int delimiter = parameter.indexOf('=');
            String key = delimiter < 0 ? parameter : parameter.substring(0, delimiter);
            return "param".equals(URLDecoder.decode(key, StandardCharsets.UTF_8));
        }

        private String target(String path, String query) {
            return withQuery(uri.getScheme() + "://" + uri.getRawAuthority() + path, query);
        }

        private static String withQuery(String base, String query) {
            return query == null ? base : base + "?" + query;
        }

        private static MusicException invalidSize() {
            return new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Cover size must be an integer from 1 to 1200");
        }
    }
}
