package cn.sky.ncm.api.more;

import static cn.sky.ncm.api.more.Support.blank;
import static cn.sky.ncm.api.more.Support.map;
import static cn.sky.ncm.api.more.Support.or;

import cn.sky.ncm.api.ApiGroup;
import cn.sky.ncm.client.Js;
import cn.sky.ncm.client.NcmClient;
import cn.sky.ncm.client.NcmEgress;
import cn.sky.ncm.client.NcmHttp;
import cn.sky.ncm.client.NcmResponse;
import cn.sky.ncm.client.RequestOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** 网易云直传的授权、登记和云盘导入。 */
@Component
public class UploadApis implements ApiGroup {

    static final String CLOUD_BUCKET = "jd-musicrep-privatecloud-audio-public";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final NcmClient client;
    private final NcmHttp http;

    public UploadApis(NcmClient client, NcmHttp http) {
        this.client = client;
        this.http = http;
    }

    @Override
    public Set<String> names() {
        return Set.of("cloud_import", "cloud_upload_token", "cloud_upload_complete");
    }

    @Override
    public Mono<NcmResponse> handle(String name, Map<String, String> q, RequestOptions opt) {
        return switch (name) {
            case "cloud_import" -> cloudImport(q, opt);
            case "cloud_upload_token" -> cloudUploadToken(q, opt);
            case "cloud_upload_complete" -> cloudUploadComplete(q, opt);
            default -> Mono.just(NcmResponse.error(501, "接口 " + name + " 尚未移植"));
        };
    }

    record NosToken(String token, String objectKey, String resourceId) {
    }

    Mono<NosToken> cloudToken(String md5, String ext, String filename, RequestOptions opt) {
        return client.request("/api/nos/token/alloc", map(
            "bucket", CLOUD_BUCKET, "ext", ext, "filename", filename, "local", false, "nos_product", 3L,
            "type", "audio", "md5", md5), opt.withCrypto("weapi")).flatMap(res -> {
                JsonNode r = res.bodyObject().path("result");
                if (!res.ok() || r.path("objectKey").asText("").isEmpty() || r.path("token").asText("").isBlank()) {
                    return Mono.error(new UploadError(NcmResponse.error(502, "获取上传授权失败")));
                }
                return Mono.just(new NosToken(r.path("token").asText(), r.path("objectKey").asText(),
                    r.path("resourceId").asText()));
            });
    }

    /** 查询云盘桶的上传节点（wanproxy LBS）。 */
    Mono<String> lbs() {
        return http.current().get().uri(URI.create("https://wanproxy.127.net/lbs?version=1.0&bucketname=" + CLOUD_BUCKET))
            .retrieve().bodyToMono(String.class)
            .timeout(Duration.ofSeconds(10))
            .onErrorMap(e -> new UploadError(NcmResponse.error(502, "获取上传服务器地址失败")))
            .flatMap(text -> {
                JsonNode n;
                try {
                    n = MAPPER.readTree(text);
                } catch (Exception e) {
                    n = JSON.textNode(text);
                }
                String server = n.path("upload").path(0).asText("");
                return NcmEgress.cloudUploadOrigin(server).map(URI::toString);
            });
    }

    /** 云盘直传登记完成后发布。 */
    Mono<NcmResponse> publish(NcmResponse info, RequestOptions o, java.util.function.Function<NcmResponse, NcmResponse> done) {
        int code = info.bodyObject().path("code").asInt();
        if (code != 200) {
            ObjectNode b = JSON.objectNode();
            b.put("code", code == 0 ? 500 : code);
            b.put("msg", or(info.bodyObject().path("msg").asText(""), "上传云盘信息失败"));
            b.set("detail", info.body());
            return Mono.just(new NcmResponse(info.status() == 0 ? 500 : info.status(), b, info.cookies()));
        }
        return client.request("/api/cloud/pub/v2", map("songid", info.bodyObject().get("songId")), o)
            .map(pub -> pub.ok() ? done.apply(pub) : pub);
    }

    /** module/cloud_import.js：按 md5 秒传导入云盘（不需要上传文件）。 */
    Mono<NcmResponse> cloudImport(Map<String, String> q, RequestOptions opt) {
        Object id = or(q.get("id"), (Object) (-2L));
        String artist = or(q.get("artist"), "未知");
        String album = or(q.get("album"), "未知");
        RequestOptions o = opt.withCrypto("");
        String songs = Js.json(List.of(map("md5", q.get("md5"), "songId", id, "bitrate", q.get("bitrate"),
            "fileSize", q.get("fileSize"))));
        return client.request("/api/cloud/upload/check/v2", map("uploadType", 0L, "songs", songs), o).flatMap(res -> {
            JsonNode songId = res.bodyObject().path("data").path(0).get("songId");
            if (!res.ok() || songId == null) {
                return Mono.just(res);
            }
            String importSongs = Js.json(List.of(map(
                "songId", MAPPER.convertValue(songId, Object.class),
                "bitrate", q.get("bitrate"),
                "song", q.get("song"),
                "artist", artist,
                "album", album,
                "fileName", Js.string(q.get("song")) + "." + Js.string(q.get("fileType")))));
            return client.request("/api/cloud/user/song/import", map("uploadType", 0L, "songs", importSongs), o);
        });
    }

    /** module/cloud_upload_token.js：只拿上传地址和 token，由前端直接把文件传到 NOS。 */
    Mono<NcmResponse> cloudUploadToken(Map<String, String> q, RequestOptions opt) {
        String md5 = q.get("md5");
        String fileSize = q.get("fileSize");
        String filename = q.get("filename");
        if (blank(md5) || blank(fileSize) || blank(filename)) {
            return Mono.just(NcmResponse.error(400, "缺少必要参数: md5, fileSize, filename"));
        }
        String bitrate = q.get("bitrate") != null ? q.get("bitrate") : "999000";
        String ext = filename.contains(".") ? filename.substring(filename.lastIndexOf('.') + 1) : "mp3";
        return client.request("/api/cloud/upload/check", map(
            "bitrate", bitrate, "ext", "", "length", fileSize, "md5", md5, "songId", "0", "version", 1L),
            opt.withCrypto("")).flatMap(check -> {
                if (!check.ok()) {
                    return Mono.just(check);
                }
                return cloudToken(md5, ext, sanitizeFilename(filename), opt).flatMap(t -> lbs().map(server -> {
                    ObjectNode d = JSON.objectNode();
                    d.set("needUpload", check.bodyObject().get("needUpload"));
                    d.set("songId", check.bodyObject().get("songId"));
                    d.put("uploadToken", t.token());
                    d.put("objectKey", t.objectKey());
                    d.put("resourceId", t.resourceId());
                    d.put("uploadUrl", server + "/" + CLOUD_BUCKET + "/" + t.objectKey().replace("/", "%2F")
                        + "?offset=0&complete=true&version=1.0");
                    d.put("bucket", CLOUD_BUCKET);
                    d.put("md5", md5);
                    d.put("fileSize", fileSize);
                    d.put("filename", filename);
                    ObjectNode b = JSON.objectNode();
                    b.put("code", 200);
                    b.set("data", d);
                    return new NcmResponse(200, b, check.cookies());
                }));
            })
            .onErrorResume(UploadError.class, e -> Mono.just(e.response));
    }

    /** module/cloud_upload_complete.js：前端传完文件后，登记到云盘并发布。 */
    Mono<NcmResponse> cloudUploadComplete(Map<String, String> q, RequestOptions opt) {
        String songId = q.get("songId");
        String resourceId = q.get("resourceId");
        String md5 = q.get("md5");
        String filename = q.get("filename");
        if (blank(songId) || blank(resourceId) || blank(md5) || blank(filename)) {
            return Mono.just(NcmResponse.error(400, "缺少必要参数: songId, resourceId, md5, filename"));
        }
        RequestOptions o = opt.withCrypto("");
        String songName = or(q.get("song"), filename.replaceFirst("\\.[^.]+$", ""));
        return client.request("/api/upload/cloud/info/v2", map(
            "md5", md5,
            "songid", songId,
            "filename", filename,
            "song", songName,
            "album", or(q.get("album"), "未知专辑"),
            "artist", or(q.get("artist"), "未知艺术家"),
            "bitrate", q.get("bitrate") != null ? q.get("bitrate") : "999000",
            "resourceId", resourceId), o)
            .flatMap(info -> publish(info, o, pub -> {
                ObjectNode d = JSON.objectNode();
                d.set("songId", info.bodyObject().get("songId"));
                d.setAll(pub.bodyObject());
                ObjectNode b = JSON.objectNode();
                b.put("code", 200);
                b.set("data", d);
                return new NcmResponse(200, b, info.cookies());
            }));
    }

    private static String sanitizeFilename(String filename) {
        return filename.replaceFirst("\\.[^.]+$", "").replaceAll("\\s", "").replace('.', '_');
    }

    /** 上传流程中途失败时携带要返回给调用方的响应。 */
    static final class UploadError extends RuntimeException {
        final NcmResponse response;

        UploadError(NcmResponse response) {
            super(response.bodyObject().path("msg").asText("upload error"), null, false, false);
            this.response = response;
        }
    }
}
