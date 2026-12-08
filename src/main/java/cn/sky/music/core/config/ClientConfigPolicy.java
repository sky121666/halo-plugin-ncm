package cn.sky.music.core.config;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 前后端共用按客户端、按版本强类型配置白名单校验器（默认上限 64 KiB）。
 * <ul>
 *   <li>校验字段类型、数值范围、枚举值、字符串长度、JSON 树深与 {@code personalOnly} 隔离；</li>
 *   <li>上游 Folia 升级出现<b>未知键时优雅忽略</b>（不破坏前端启动）；</li>
 *   <li>损坏配置可通过 {@link #sanitizeOrEmpty} 回退到可启动默认值。</li>
 * </ul>
 */
public class ClientConfigPolicy {

    public static final int DEFAULT_MAX_BYTES = 65536;
    public static final int DEFAULT_MAX_DEPTH = 6;
    public static final int DEFAULT_MAX_STRING_LEN = 2048;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record FieldRule(
        String type,
        Set<String> enumValues,
        Double min,
        Double max,
        Integer maxLength,
        boolean personalOnly
    ) {
    }

    private final String client;
    private final int schemaVersion;
    private final int maxBytes;
    private final int maxDepth;
    private final Map<String, FieldRule> fields;

    public ClientConfigPolicy(String client, int schemaVersion, int maxBytes, int maxDepth, Map<String, FieldRule> fields) {
        this.client = client;
        this.schemaVersion = schemaVersion;
        this.maxBytes = maxBytes <= 0 ? DEFAULT_MAX_BYTES : Math.min(maxBytes, DEFAULT_MAX_BYTES);
        this.maxDepth = maxDepth <= 0 ? DEFAULT_MAX_DEPTH : maxDepth;
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    public static ClientConfigPolicy load(InputStream in) throws IOException {
        JsonNode root = MAPPER.readTree(in);
        String client = root.path("client").asText("folia");
        int schemaVersion = root.path("schemaVersion").asInt(1);
        int maxBytes = root.path("maxBytes").asInt(DEFAULT_MAX_BYTES);
        int maxDepth = root.path("maxDepth").asInt(DEFAULT_MAX_DEPTH);
        Map<String, FieldRule> map = new LinkedHashMap<>();
        JsonNode fieldsNode = root.path("fields");
        if (fieldsNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = fieldsNode.fields();
            while (it.hasNext()) {
                var e = it.next();
                JsonNode spec = e.getValue();
                Set<String> enums = new LinkedHashSet<>();
                if (spec.has("values") && spec.get("values").isArray()) {
                    spec.get("values").forEach(v -> enums.add(v.asText()));
                }
                Double min = spec.has("min") && spec.get("min").isNumber() ? spec.get("min").asDouble() : null;
                Double max = spec.has("max") && spec.get("max").isNumber() ? spec.get("max").asDouble() : null;
                Integer maxLen = spec.has("maxLength") && spec.get("maxLength").isInt() ? spec.get("maxLength").asInt() : null;
                boolean personalOnly = spec.path("personalOnly").asBoolean(false);
                map.put(e.getKey(), new FieldRule(spec.path("type").asText("string"), Set.copyOf(enums), min, max, maxLen, personalOnly));
            }
        }
        return new ClientConfigPolicy(client, schemaVersion, maxBytes, maxDepth, map);
    }

    public String client() {
        return client;
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public int maxBytes() {
        return maxBytes;
    }

    public record SanitizedResult(ObjectNode accepted, Set<String> ignoredUnknownKeys) {
    }

    /**
     * 写端严格校验：
     * <ul>
     *   <li>总字节超限 / 树深超限 / 非 JSON 对象 / 已知字段类型或范围错误 / 站点默认值含 {@code personalOnly} → 抛出 400；</li>
     *   <li>未知键（例如新旧 Folia 版本差异）优雅忽略并记录在 {@code ignoredUnknownKeys} 中。</li>
     * </ul>
     */
    public SanitizedResult validateAndFilter(String rawJson, boolean siteDefaultsContext) {
        if (rawJson == null || rawJson.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "Config payload exceeds max " + maxBytes + " UTF-8 bytes");
        }
        final JsonNode root;
        try {
            root = MAPPER.readTree(rawJson);
        } catch (IOException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Malformed JSON config", e);
        }
        if (root == null || !root.isObject()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Config root must be a JSON object");
        }
        assertDepth(root, 0);

        ObjectNode accepted = MAPPER.createObjectNode();
        Set<String> ignored = new LinkedHashSet<>();
        Iterator<Map.Entry<String, JsonNode>> it = root.fields();
        while (it.hasNext()) {
            var e = it.next();
            String key = e.getKey();
            if ("__proto__".equals(key) || "constructor".equals(key) || "prototype".equals(key)) {
                ignored.add(key);
                continue;
            }
            FieldRule rule = fields.get(key);
            if (rule == null) {
                ignored.add(key);
                continue;
            }
            if (siteDefaultsContext && rule.personalOnly()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    "Personal-only field forbidden in site defaults: " + key);
            }
            JsonNode val = e.getValue();
            if (!matchesRule(val, rule)) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    "Invalid value for config field: " + key);
            }
            accepted.set(key, val);
        }
        return new SanitizedResult(accepted, Set.copyOf(ignored));
    }

    /** 读端容错清洗：损坏或违规字段自动丢弃，保证前台始终可启动。 */
    public ObjectNode sanitizeOrEmpty(String rawJson, boolean siteDefaultsContext) {
        if (rawJson == null || rawJson.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode root = MAPPER.readTree(rawJson);
            if (root == null || !root.isObject() || exceedsDepth(root, 0)) {
                return MAPPER.createObjectNode();
            }
            ObjectNode accepted = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> it = root.fields();
            while (it.hasNext()) {
                var e = it.next();
                FieldRule rule = fields.get(e.getKey());
                if (rule == null) continue;
                if (siteDefaultsContext && rule.personalOnly()) continue;
                if (matchesRule(e.getValue(), rule)) {
                    accepted.set(e.getKey(), e.getValue());
                }
            }
            return accepted;
        } catch (IOException e) {
            return MAPPER.createObjectNode();
        }
    }

    private void assertDepth(JsonNode node, int depth) {
        if (exceedsDepth(node, depth)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Config JSON exceeds max depth " + maxDepth);
        }
    }

    private boolean exceedsDepth(JsonNode node, int depth) {
        if (depth > maxDepth) return true;
        if (node.isObject() || node.isArray()) {
            for (JsonNode child : node) {
                if (exceedsDepth(child, depth + 1)) return true;
            }
        }
        return false;
    }

    private static boolean matchesRule(JsonNode val, FieldRule rule) {
        if (val == null || val.isNull()) return false;
        return switch (rule.type()) {
            case "boolean" -> val.isBoolean();
            case "number" -> {
                if (!val.isNumber()) yield false;
                double d = val.asDouble();
                if (!Double.isFinite(d)) yield false;
                if (rule.min() != null && d < rule.min()) yield false;
                if (rule.max() != null && d > rule.max()) yield false;
                yield true;
            }
            case "enum" -> val.isTextual() && rule.enumValues().contains(val.asText());
            case "color" -> val.isTextual() && val.asText().matches("^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$");
            case "string" -> {
                if (!val.isTextual()) yield false;
                String s = val.asText();
                int limit = rule.maxLength() == null ? DEFAULT_MAX_STRING_LEN : rule.maxLength();
                // 禁止外部 url(...) / javascript: 注入
                String lower = s.toLowerCase();
                if (lower.contains("javascript:") || lower.contains("url(")) yield false;
                yield s.length() <= limit;
            }
            default -> false;
        };
    }
}
