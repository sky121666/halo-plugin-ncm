package cn.sky.music.provider.netease;

import static cn.sky.music.provider.netease.NeteaseProvider.extractCookieValue;
import static cn.sky.music.provider.netease.NeteaseProvider.formEncode;
import static cn.sky.music.provider.netease.NeteaseProvider.toJson;
import static java.nio.charset.StandardCharsets.UTF_8;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;

final class NeteaseXeapi {

    private static final String KEY_URL = "https://interface.music.163.com/api/bsr/sk/get";
    private static final String BASE = "https://interface3.music.163.com/xeapi/";
    private static final String ANDROID_UA =
        "NeteaseMusic/9.5.61.260802021928(9005061);Dalvik/2.1.0 (Linux; U; Android 12; HBN-AL00 Build/cd737a2.0)";
    private static final String CONTENT_TYPE = "application/x-www-form-urlencoded;charset=utf-8";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final int MAX_KEYS = 256;
    private static final Duration KEY_TTL = Duration.ofMinutes(30);

    private record CachedKey(RegisteredKey key, Instant expiresAt) {}

    private final ConcurrentHashMap<String, CachedKey> keys = new ConcurrentHashMap<>();
    private final SafeHttpClient http;
    private final MusicClock clock;

    NeteaseXeapi(SafeHttpClient http, MusicClock clock) {
        this.http = http;
        this.clock = clock;
    }

    Mono<JsonNode> execute(String path, Map<String, String> form, String cookie, String appVersion, boolean readOnly) {
        String deviceId = extractCookieValue(cookie, "deviceId");
        return Mono.defer(() -> {
            CachedKey cached = deviceId == null ? null : keys.get(deviceId);
            if (cached == null || !clock.now().isBefore(cached.expiresAt())) {
                return fresh(deviceId, path, form, cookie, appVersion);
            }
            return send(cached.key(), deviceId, path, form, cookie, appVersion)
                .onErrorResume(error -> {
                    if (error instanceof MusicException ex && ex.errorCode() != MusicErrorCode.PROTOCOL_ERROR
                        && ex.errorCode() != MusicErrorCode.UPSTREAM_UNAVAILABLE
                        && ex.errorCode() != MusicErrorCode.TIMEOUT) {
                        return Mono.error(error);
                    }
                    keys.remove(deviceId, cached);
                    if (!readOnly) {
                        return Mono.error(error);
                    }
                    return fresh(deviceId, path, form, cookie, appVersion);
                });
        });
    }

    private Mono<JsonNode> fresh(String deviceId, String path, Map<String, String> form, String cookie, String appVersion) {
        return registration(deviceId).flatMap(key -> {
            CachedKey entry = new CachedKey(key, clock.now().plus(KEY_TTL));
            return send(key, deviceId, path, form, cookie, appVersion)
                .doOnNext(ignored -> remember(deviceId, entry));
        });
    }

    private synchronized void remember(String deviceId, CachedKey entry) {
        if (keys.size() >= MAX_KEYS && !keys.containsKey(deviceId)) {
            keys.keySet().stream().findFirst().ifPresent(keys::remove);
        }
        keys.put(deviceId, entry);
    }

    private Mono<JsonNode> send(RegisteredKey key, String deviceId, String path, Map<String, String> form,
        String cookie, String appVersion) {
        return Mono.defer(() -> {
            Map<String, String> envelope = new LinkedHashMap<>();
            String content = formEncode(form);
            if (!content.isEmpty()) {
                envelope.put("content", content);
            }
            envelope.put("queryString", "e_r=true");
            Map<String, String> encrypted;
            try {
                encrypted = NeteaseCrypto.xeapi(toJson(envelope), key.publicKey(), key.version(), key.sk());
            } catch (IllegalArgumentException | IllegalStateException error) {
                return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云 XEAPI 密钥无效"));
            }
            String version = String.valueOf(clock.now().getEpochSecond());
            Map<String, List<String>> headers = new LinkedHashMap<>(Map.of(
                "Content-Type", List.of(CONTENT_TYPE),
                "User-Agent", List.of(ANDROID_UA),
                "X-Client-Enc-State", List.of("ENCRYPTED"),
                "x-aeapi", List.of("true"),
                "x-os", List.of("android"),
                "x-osver", List.of("16"),
                "x-appver", List.of(appVersion),
                "x-buildver", List.of(version),
                "x-deviceid", List.of(deviceId),
                "x-sdeviceid", List.of(deviceId)
            ));
            headers.put("Cookie", List.of(androidCookie(cookie, appVersion, version, deviceId)));
            String musicU = extractCookieValue(cookie, "MUSIC_U");
            if (musicU != null) {
                headers.put("x-music-u", List.of(musicU));
            }
            return http.execute(SafeHttpClient.Request.post(BASE + path, headers,
                    formEncode(encrypted).getBytes(UTF_8), null))
                .map(response -> NeteaseProvider.decodeResponse(response, true));
        });
    }

    private Mono<RegisteredKey> registration(String deviceId) {
        return Mono.defer(() -> {
            if (deviceId == null || deviceId.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云 XEAPI 缺少设备标识"));
            }
            String nonce = String.valueOf(RANDOM.nextLong(1_000_000_000_000_000L, 10_000_000_000_000_000L));
            String timestamp = String.valueOf(clock.now().toEpochMilli());
            Map<String, String> query = Map.ofEntries(
                Map.entry("appVersion", "9.5.61"), Map.entry("currentKeyVersion", ""), Map.entry("deviceId", deviceId),
                Map.entry("nonce", nonce), Map.entry("os", "android"), Map.entry("requestType", "active"),
                Map.entry("signature", NeteaseCrypto.xeapiKeySignature(timestamp, nonce)),
                Map.entry("t1", ""), Map.entry("t2", ""), Map.entry("timestamp", timestamp), Map.entry("uid", ""));
            Map<String, List<String>> headers = Map.of("Content-Type", List.of(CONTENT_TYPE),
                "User-Agent", List.of(ANDROID_UA), "Cookie", List.of(formEncode(Map.of("deviceId", deviceId))));
            return http.execute(SafeHttpClient.Request.post(KEY_URL, headers, formEncode(query).getBytes(UTF_8), null))
                .map(response -> parseRegistration(NeteaseProvider.decodeResponse(response, false).path("data"), nonce));
        });
    }

    private static RegisteredKey parseRegistration(JsonNode data, String nonce) {
        String timestamp = data.path("timestamp").asText("");
        String signature = data.path("signature").asText("");
        if (timestamp.isBlank() || !MessageDigest.isEqual(signature.getBytes(UTF_8),
            NeteaseCrypto.xeapiKeySignature(timestamp, nonce).getBytes(UTF_8))) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云 XEAPI 密钥响应签名无效");
        }
        try {
            JsonNode key = MAPPER.readTree(NeteaseCrypto.xeapiPublicKeyDecrypt(data.path("encryptedData").asText()));
            String publicKey = key.path("publicKey").asText("");
            String version = key.path("version").asText("");
            String sk = key.path("sk").asText("");
            if (!publicKey.isBlank() && !version.isBlank() && !sk.isBlank()) {
                return new RegisteredKey(publicKey, version, sk);
            }
        } catch (Exception error) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云 XEAPI 密钥响应无效");
        }
        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云 XEAPI 密钥响应缺少字段");
    }

    private static String androidCookie(String cookie, String appVersion, String version, String deviceId) {
        Map<String, String> fields = NeteaseProvider.cookieFields(cookie);
        fields.put("os", "android");
        fields.put("osver", "16");
        fields.put("appver", appVersion);
        fields.put("buildver", version);
        fields.put("sDeviceId", deviceId);
        return NeteaseProvider.cookieHeader(fields);
    }

    private record RegisteredKey(String publicKey, String version, String sk) {
    }
}
